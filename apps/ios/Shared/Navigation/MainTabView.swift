//
//  MainTabView.swift
//  POPOPX (iOS)
//
//  Phase four: the classic four-tab bottom navigation: Chats / Contacts / Cabin / Me.
//  On 2026-11-21 a fifth tab was added between Cabin and Me - Discover (`Shared/Features/Discover/`), the
//  commercial plaza. The four notes below are kept as the phase-four record they are; where one of them says "four",
//  it means the four pages that phase built, not the size of today's bar. The counts that ARE load-bearing today -
//  the enum, the `TabView` children, the wording table and the labels' measured fit - are all five.
//
//  This project previously had no bottom navigation TabView: in `Shared`, `TabView(selection:)` appeared in only 3 places, all of them paged content carousels
//  (WhatsNewView.swift:819, ChatItemInfoView.swift:94, OnboardingCards.swift:146), and the main interface was
//  `ContentView` laying `ChatListView` out directly. This file replaces the root content with a four-tab shell; all four pages are newly built in this phase,
//  and the old `Shared/Views/ChatList/ChatListView.swift` is kept as is and no longer mounted at the root.
//
//  Three structural decisions:
//
//  1. **Chats and Cabin carry their own NavigationStack; Contacts, Discover and Me are wrapped by this file.**
//     The field that opens a conversation is `ChatModel.chatId` (ChatModel.swift:411), and the unified entry point that writes it is
//     `ItemsModel.loadOpenChat(_:)` (ChatModel.swift:113, write point :120) and `loadOpenChatNoWait` (:139/:148),
//     with callers including notifications (NtfManager.swift:81), deep link / connection setup (POPOPXAPI.swift:1091, :1825, :2182, :2849),
//     opening attachments (ChatModel.swift:1303) and creating a new contact (CIMemberCreatedContactView.swift:29).
//     And the only place in the whole project that turns that field into pushing one page is the old ChatListView's stack-path binding
//     (ChatListView.swift:210-217). That binding must stay inside the Chats page, or the shell would cut off opening a conversation from a notification.
//     Of the five tabs: Contacts (:150), Discover (:179) and Me (:185) are wrapped by the shell's NavigationStack, the middle
//     carrying only inline Sheets while Contacts and Me each carry an explicit path (`PopopxContactsNavTrack` / `PopopxSettingsNavTrack`)
//     so a page inside them can pop the stack when a flow finishes, Discover because its service tiles open detail sheets that need a bar to present from. Chats (:145) and Cabin
//     hold their own `NavigationStack(path:)` — Cabin has since 2026-11-20, and from this round the root of that tab is `PopopxMeshPlazaRootView`
//     (with its own root stack, landing on the full-screen plaza inside the package, `PopopxCabinView.swift:353`), and the old panel became its full-height drawer,
//     so the shell here still hosts only the bare page (:172): the `path` that async push binds to belongs to the page inside the drawer itself.
//     The `navigationDestination` registrations for the three server sub-pages of Me / All settings are also mounted at this tab's stack root (:192-198):
//     a value-based link only recognises the stack that carries it, and the settings page is pushed from this page through a destination closure, so a closure-pushed page writing its own registration
//     does not take effect by a single line, which is the root cause of Relay servers merely redrawing All settings when tapped.
//
//  2. **Unread counts use existing interfaces only.** The Chats tab's badge goes through
//     `ChatModel.totalUnreadCountForAllUsers()` (ChatModel.swift:1187, including aggregation across anonymous identities),
//     and this file computes no second unread definition; the pending-confirmation counts of Cabin/pairing are presented on their own pages and not repeated on the tab label.
//
//  3. **Opening a conversation from another tab must first switch the tab to Chats.** The stack that presents the conversation lives inside the Chats page (decision 1), so after other pages
//     call `ItemsModel.shared.loadOpenChat(_:)`, this file uses `onChange(of: chatModel.chatId)`
//     to switch the selected tab over; without that line, a conversation row on the Contacts page does nothing at all while the Chats tab has never been visited.
//
//  Colours, font sizes and corner radii all come from `Shared/Theme/PopopxTheme.swift` (PopopxPalette / PopopxMetrics / PopopxType /
//  PopopxMaterial), and this file contains no bare colour value or bare font size. The tab syntax deliberately uses `TabView(selection:) + .tabItem`
//  (not deprecated, available on iOS 17) and not the `Tab {}` builder that only exists on iOS 18: the minimum version the main project resolves to was measured as
//  `IPHONEOS_DEPLOYMENT_TARGET = 17.0` (the pbxproj writes `$(RECOMMENDED_IPHONEOS_DEPLOYMENT_TARGET)`, and
//  `xcodebuild -showBuildSettings` resolves it under SDK iphonesimulator27.2 to 17.0); meanwhile
//  `PopopxMeshKit/Package.swift:13` is still the `.iOS(.v15)` kept by ruling A, which is the package-side floor and does not reach here.
//  Conversely, `tabBarMinimizeBehavior` measured as **iOS 26.0+** (the gate log's own words:
//  "'tabBarMinimizeBehavior' is only available in iOS 26.0 or newer"), so it must be gated on a 17.0 target,
//  see `popopxTabBarKept()` at the end of the file: that is a branch that really exists, not dead code.
//
//  ⚠️ Another measured correction: `ENABLE_PREVIEWS = NO` does not exempt the body of `#Preview` from type checking, and the first error of the Phase 4 gate
//  came from the preview on the Cabin page. The `#Preview` in this file is compiled the same way, so changing it is the same as changing code.
//
//  ⚠️ Xcode project integration: this file must be dragged into the POPOPX (iOS) target by hand. The iron rule forbids scripts from modifying project.pbxproj.
//

import SwiftUI
import UIKit
import POPOPXChat

// MARK: - Tabs

/// The five tabs, in bar order. The `Hashable` enum values serve directly as the `TabView` selection, avoiding a bare Int ordering.
enum PopopxTab: String, Hashable, CaseIterable {
    case chats
    case contacts
    /// The offline mesh plaza (`PopopxMeshKit/`). It sits in the center (third of five) because the Cabin is the
    /// user's own private space — the place they return to most — and the center position is where the thumb
    /// lands naturally on a 393 pt screen.
    case cabin
    /// The commercial plaza (`Shared/Features/Discover/`). It sits fourth from the left, between Cabin and Me,
    /// so the right-hand end holds the user's own profile (Me) rather than a public-facing directory.
    case discover
    case me

    var title: String {
        switch self {
        case .chats: return PopopxMainTabCopy.chats
        case .contacts: return PopopxMainTabCopy.contacts
        case .cabin: return PopopxMainTabCopy.cabin
        case .discover: return PopopxMainTabCopy.discover
        case .me: return PopopxMainTabCopy.me
        }
    }

    /// Icons carry recognition only, not colour: the selected colour is given uniformly by `tint` (§1.1, colours express channel semantics only).
    var symbol: String {
        switch self {
        case .chats: return "bubble.left.and.bubble.right"
        case .contacts: return "person.2"
        // Outline, like the other four: the brief offered `safari.fill` and `sparkles.rectangle.stack.fill`, and a single
        // filled glyph in a row of outlined ones reads as a different state rather than a different place.
        case .discover: return "safari"
        case .cabin: return "antenna.radiowaves.left.and.right"
        case .me: return "person.crop.circle"
        }
    }
}

// MARK: - The path of the All settings stack

/// The holder of the path of the stack that carries All settings. The two hosts each new up their own and never share: `MainTabView`'s Me tab
/// and `UserPickerSheetView` (Add friend / switch identity / settings). `PopopxSettingsView` reads it through
/// `@Environment(PopopxSettingsNavTrack.self)`, **deliberately with no default value**: a host that misses the injection crashes during development,
/// which is easier to find than a dead row that does nothing when tapped.
///
/// The type is written in this file rather than a new one: the iron rule forbids scripts from editing `project.pbxproj`, so new types are always folded into an already compiled file.
///
/// Reason for existing, from the 2026-11-20 on-device walkthrough, round 2: **the registration position is not the lever**.
/// Tapping Me / All settings / Relay and servers only redrew the current page and pushed only when Back was pressed, and both spellings failed:
/// first the registration was written in All settings itself (before `8dea049d3`), then it was moved up to the stack root (`8dea049d3`). The symptoms were word for word the same,
/// while ProtocolServersView.swift:295-298 states that for one type only the registration nearest the stack root is kept, so the second placement is the correct one.
/// What was broken was not resolution but the **activation** of the `NavigationLink(value:)` hop: it binds writing a value into the stack's path and finding the registration by value
/// into the same tap, so once the tap is swallowed by a row rebuild the value stays behind in an uncommitted transaction and only comes out on the next navigation event (Back).
/// The fix replaces that hop with the same deterministic push used by the track verified on a real device in the Chats tab: the stack root holds an explicit path
/// (`NavigationStack(path:)`), the row body is an ordinary `Button`, and a tap performs a single state assignment, the same mechanism by which
/// `ChatsListView.swift:209-212` opens a conversation from `chatModel.chatId`.
/// The four hops further down (yourServers / serverOperator / protocol servers / chat relay) are still value-based links, resolved by the three registrations at the stack root,
/// since they sit in the same stack as `NetworkAndServers` and are the only value-based stretch of this track.
@MainActor
@Observable
final class PopopxSettingsNavTrack {
    var path = NavigationPath()
}

/// The path of the Contacts tab's stack, held at the shell for the same reason as `PopopxSettingsNavTrack`:
/// the stack is created here, so a page deep inside it has no way to pop it on its own. The one caller is the
/// create-group flow (`PopopxCreateGroupView.finishCreating`): it finishes by opening the new conversation in the
/// Chats tab, and the page it finishes from was *pushed* onto this stack — `dismissAllSheets` only dismisses sheets,
/// so without this reset switching back to Contacts landed on the finished create-group page instead of the address book.
@MainActor
@Observable
final class PopopxContactsNavTrack {
    var path = NavigationPath()

    /// Pops the tab back to the address book. A no-op when the stack is already at its root.
    func reset() {
        path = NavigationPath()
    }
}

// MARK: - Adaptive layout

/// Window-driven layout metrics for foldables, Split View and Stage Manager.
///
/// Everything here derives from the two size classes and the measured window width. The device
/// idiom and the physical screen are deliberately never consulted: a foldable's outer screen, its
/// unfolded inner screen and a resized window all come through the same door, and the layout
/// answers the window it is actually in rather than the hardware it happens to run on.
///
/// Folding this type into `MainTabView.swift` (rather than adding `PopopxAdaptiveLayout.swift`)
/// keeps `project.pbxproj` untouched, the same precedent as `PopopxSettingsNavTrack` above.
struct PopopxAdaptiveLayout: Equatable {
    /// The widest a message bubble (and every task card drawn inside one) may get.
    static let maxMessageWidth: CGFloat = 560
    /// The centred column the conversation and its composer live in on wide windows.
    static let readingColumnWidth: CGFloat = 760
    /// A sidebar narrower than this cannot hold a chat row *and* the telemetry top row (the
    /// sidebar's header runs the compact identity capsule, whose fixed cluster needs ~326pt);
    /// wider than that wastes the detail pane.
    static let sidebarMinWidth: CGFloat = 330
    static let sidebarIdealWidth: CGFloat = 320
    static let sidebarMaxWidth: CGFloat = 360
    /// The least width a detail pane must keep before two columns are worth showing at all.
    static let detailMinWidth: CGFloat = 480

    var horizontalSizeClass: UserInterfaceSizeClass? = nil
    var verticalSizeClass: UserInterfaceSizeClass? = nil
    var windowWidth: CGFloat = 0

    var isRegularWidth: Bool { horizontalSizeClass == .regular }
    var isLandscapePhone: Bool { horizontalSizeClass == .regular && verticalSizeClass == .compact }

    /// Regular width alone is not enough: a genuinely narrow window (Split View at the minimum,
    /// a foldable outer screen that happens to report regular) must keep the single-column flow,
    /// or the detail pane would fall under the width its rows were designed for.
    var showsTwoColumn: Bool {
        isRegularWidth && windowWidth >= Self.sidebarMinWidth + Self.detailMinWidth
    }

    /// 30% of the window, clamped to the list's own budget.
    var sidebarWidth: CGFloat {
        guard windowWidth > 0 else { return Self.sidebarIdealWidth }
        return min(Self.sidebarMaxWidth, max(Self.sidebarMinWidth, windowWidth * 0.3))
    }

    /// The catalogue grid: three tiles per row once the window can actually seat them, and
    /// strictly two below that — a narrow window never gets a squeezed third column.
    var discoverGridColumnCount: Int {
        showsTwoColumn && windowWidth >= 900 ? 3 : 2
    }

    /// Caps content at the reading column; never grows a narrow window.
    func cappedContentWidth(_ available: CGFloat) -> CGFloat {
        min(available, Self.readingColumnWidth)
    }
}

private struct PopopxAdaptiveLayoutKey: EnvironmentKey {
    static let defaultValue = PopopxAdaptiveLayout()
}

extension EnvironmentValues {
    /// The window's adaptive metrics, injected once at the shell root.
    var popopxAdaptiveLayout: PopopxAdaptiveLayout {
        get { self[PopopxAdaptiveLayoutKey.self] }
        set { self[PopopxAdaptiveLayoutKey.self] = newValue }
    }
}

private struct PopopxWindowWidthKey: PreferenceKey {
    static var defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = max(value, nextValue())
    }
}

/// Measures the window and injects `PopopxAdaptiveLayout` into the whole shell.
struct PopopxAdaptiveLayoutHost: ViewModifier {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @State private var windowWidth: CGFloat = 0

    func body(content: Content) -> some View {
        content
            .environment(
                \.popopxAdaptiveLayout,
                PopopxAdaptiveLayout(
                    horizontalSizeClass: horizontalSizeClass,
                    verticalSizeClass: verticalSizeClass,
                    windowWidth: windowWidth
                )
            )
            .background {
                GeometryReader { proxy in
                    Color.clear.preference(key: PopopxWindowWidthKey.self, value: proxy.size.width)
                }
            }
            .onPreferenceChange(PopopxWindowWidthKey.self) { windowWidth = $0 }
    }
}

/// The resting state of an empty detail pane: centred, width-capped, and it respects the safe
/// area so a fold's hinge inset or a keyboard never cuts through the card.
struct PopopxSplitPlaceholder: View {
    let systemImage: String
    let title: String
    let note: String

    var body: some View {
        VStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: systemImage)
                .font(.largeTitle)
                .foregroundStyle(PopopxPalette.labelHint)
                .accessibilityHidden(true)
            Text(title)
                .font(PopopxType.title)
                .foregroundStyle(PopopxPalette.label)
            Text(note)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .multilineTextAlignment(.center)
        .padding(PopopxMetrics.spaceXL)
        .frame(maxWidth: PopopxAdaptiveLayout.maxMessageWidth)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(PopopxPalette.base)
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Five-tab shell

@MainActor
struct MainTabView: View {
    @EnvironmentObject private var chatModel: ChatModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var selection: PopopxTab = .chats

    /// The in-memory copy of the servers for the Me / All settings / Relay and servers track, on the same definition as ChatListView.swift:83:
    /// whoever carries the stack holds the `SaveableSettings`, and the `serversDestination` closure binds to this very copy.
    /// The page itself asks whether to save when going back (NetworkAndServers.swift:149); this file does not handle saving.
    @StateObject private var meshServers = SaveableSettings()

    /// The path of the Me tab's stack: it carries the only value-based stretch (the three server pages), see `PopopxSettingsNavTrack`.
    @State private var meTrack = PopopxSettingsNavTrack()

    /// The path of the Contacts tab's stack, see `PopopxContactsNavTrack`.
    @State private var contactsTrack = PopopxContactsNavTrack()

    var body: some View {
        TabView(selection: $selection) {
            // Chats: brings its own NavigationStack (see decision 1 in the file header).
            ChatsListView()
                .tabItem { tabLabel(.chats) }
                .tag(PopopxTab.chats)
                .badge(unreadCount > 0 ? Text("\(unreadCount)") : nil)

            NavigationStack(path: $contactsTrack.path) {
                PopopxContactsView()
            }
            .environment(contactsTrack)
            .tabItem { tabLabel(.contacts) }
            .tag(PopopxTab.contacts)

            // The Cabin tab lands directly on the full-screen plaza inside the package from this round on: the root is `PopopxMeshPlazaRootView`
            // (`PopopxCabinView.swift`), which brings its own root stack, so the shell still hosts only the bare page here. The old Cabin panel
            // (`PopopxCabinView`) is no longer the root of this tab; it is now the full-height drawer summoned by the capsule in the middle of the root top bar,
            // and the page inside the drawer keeps holding its own `NavigationStack(path:)` for unchanged reasons, it merely moved into the drawer:
            // its private chat pushes one more page after sending an offline connection invitation, the action is async, and only the
            // `path` bound to its own stack can keep pushing after that (the `NavigationStack(path: $path)` line at `PopopxCabinView.swift:774`);
            // Mounting it as a page of the root stack would give either two navigation bars or all four `path.append` calls landing nowhere, so the whole block is pressed in from outside
            // rather than pushed into it.
            // Real device round 8, task one: this tab is full-screen immersive (the five bottom-bar items step aside on the root screen, declared by the tab itself),
            // so the only cross-cutting navigation left in this tab is the Back button in the top-left corner of the top bar, and what it writes is the very `selection` below.
            // A binding is passed here rather than a newly minted routing object: `selection` is already the single source of truth for the selected tab (decision 3 and
            // the `onChange(of: chatModel.chatId)` below both write it), and wrapping one more layer in `@Observable` would create
            // a second holder; and an init missing one parameter fails to compile, which is easier to find than a button that does nothing (same reasoning as `PopopxSettingsNavTrack`
            // deliberately having no default value). The bottom bar's hidden declaration lives in the content of its own tab, not on the `TabView`, because
            // hanging it on the `TabView` would have to derive a value from `selection`, and that one statement would override `ChatsListView.swift:268/275/285/405`,
            // the per-page `.hidden` declarations named there (across the previous seven on-device walkthrough rounds, only those four placements, mounted this way, were signed off).
            PopopxMeshPlazaRootView(tabSelection: $selection)
                .tabItem { tabLabel(.cabin) }
                .tag(PopopxTab.cabin)

            // Discover: the shell's stack is the only stack this tab has. A service tile opens a detail sheet
            // over a plaza that is itself a root page, so the sheet needs the bar this wrapper provides;
            // `PopopxDiscoverView` therefore starts at its `ScrollView` and attaches its title to this stack.
            NavigationStack {
                PopopxDiscoverView()
            }
            .tabItem { tabLabel(.discover) }
            .tag(PopopxTab.discover)

            NavigationStack(path: $meTrack.path) {
                PopopxMeView()
                    // The registrations for the three server pages are at the stack root (same definition as NetworkAndServers.swift:214-216
                    // and ProtocolServersView.swift:295-298: for one type only the registration nearest the stack root is kept),
                    // and they share those three types and those three functions with the old track at ChatListView.swift:120-128.
                    // The All settings / Relay and servers hop is no longer a value-based link but
                    // `Button { meTrack.path.append(.networkAndServers) }`; see `PopopxSettingsNavTrack`.
                    .navigationDestination(for: ServersDestination.self) { destination in
                        serversDestination(destination, ss: meshServers, servers: $meshServers.servers)
                    }
                    .navigationDestination(for: ProtocolServerSelection.self) { selection in
                        protocolServerDestination(selection, servers: $meshServers.servers)
                    }
                    .navigationDestination(for: ChatRelaySelection.self) { selection in
                        chatRelayDestination(selection, servers: $meshServers.servers)
                    }
            }
            .environment(meTrack)
            .tabItem { tabLabel(.me) }
            .tag(PopopxTab.me)
        }
        .tint(PopopxPalette.brand)
        .background(PopopxPalette.base)
        .toolbarBackground(PopopxMaterial.bar, for: .tabBar)
        .toolbarBackground(.visible, for: .tabBar)
        .popopxTabBarKept()
        // Re-tap on the already-selected Messages tab: SwiftUI reports only selection *changes*,
        // so the probe below counts those taps and the Chats page consumes the counter.
        .background { PopopxChatsTabTapProbe().frame(width: 0, height: 0) }
        // The one injection point: every tab below reads `\.popopxAdaptiveLayout` and answers the
        // window, not the device — folding, unfolding and a resized Split View all land here.
        .modifier(PopopxAdaptiveLayoutHost())
        .onChange(of: selection) { _, _ in
            PopopxHaptics.selection()
        }
        // The connectivity explainer's radar shortcut asks the shell to land on Cabin; the tab owns
        // `selection`, the sheet cannot write it, so it posts and the shell moves.
        .onReceive(NotificationCenter.default.publisher(for: .popopxCabinRadarRequested)) { _ in
            selection = .cabin
        }
        // Decision 3: whichever tab opens a conversation, it must land in the Chats tab to be presented.
        // The conversation page is driven by `ChatModel.chatId`, and the stack that turns it into a pushed page lives inside the Chats page (file-header decision 1);
        // the Contacts page calls `ItemsModel.shared.loadOpenChat(_:)` under the same convention
        // (PopopxContactsView.swift:243, :1067 -> ChatModel.swift:113 writes it at :120),
        // and if the Chats tab has never been visited that stack does not exist yet, so this onChange is the only place that catches it.
        .onChange(of: chatModel.chatId) { _, chatId in
            if chatId != nil {
                // `selection` is this view's own @State feeding `TabView(selection:)`; writing it inside
                // this view's update pass is the pattern SwiftUICore faults on.
                Task { selection = .chats }
            }
        }
        // The 30-day renewal sweep runs when the app comes back to the foreground, not on a timer: a service
        // whose window closed while the phone was in a pocket must be settled the moment the user looks at it,
        // and a background timer would be a second clock to keep honest about (`DiscoverSubscriptionManager.onSceneActive`).
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                DiscoverSubscriptionManager.shared.onSceneActive()
                // A staged server-cluster frame is, by construction, one that arrived while the app was backgrounded, and the wait is
                // bounded by the signature's expiry rather than by anything here. Coming back to the foreground is the moment it can be
                // applied *and* watched, so this is where it is promoted; the call exits immediately when nothing is staged.
                Task { await PopopxServerConfigSignalHandler.shared.promoteStagedIfNeeded() }
            }
        }
        .onAppear {
            DiscoverSubscriptionManager.shared.onSceneActive()
            // The plaintext unpack cache is only ever meant to outlive one session,
            // so its purge observer is installed with the tab bar and not per view.
            PopopxUnpackLifecycleGuard.shared.install()
            // The same promotion, for the case that has no scenePhase change to wait for: the process was killed while a window was
            // still open. `promoteStagedIfNeeded` settles an interrupted probe before it looks at the staged frame, so one call covers
            // both halves of the launch path.
            Task { await PopopxServerConfigSignalHandler.shared.promoteStagedIfNeeded() }
            // The official configuration conversations, joined once per profile. This is the seam because
            // reaching the tab bar is what proves both halves of the precondition: a profile exists, and
            // the controller has started enough to answer a request. The delay is not decoration - a
            // subscription issued into the middle of launch is one whose failure has no dialog left to
            // explain it, and `seedOfficialSubscriptions` is silent by design. It never re-joins what the
            // user has left, because the decision is a persisted marker and not the chat list.
            Task {
                try? await Task.sleep(nanoseconds: PopopxOfficialConfigLinks.seedingDelayNanoseconds)
                await PopopxServerConfigSignalHandler.shared.seedOfficialSubscriptions()
            }
        }
        // A second profile made inside a running process never passes through `onAppear`, so the launch
        // seam above would leave it unsubscribed until the next cold start; the marker is per profile, so
        // this fires exactly once for the new one and returns immediately for a switch back to an old one.
        .onChange(of: chatModel.currentUser?.userId) { _, _ in
            Task {
                try? await Task.sleep(nanoseconds: PopopxOfficialConfigLinks.seedingDelayNanoseconds)
                await PopopxServerConfigSignalHandler.shared.seedOfficialSubscriptions()
            }
        }
        // The signed H5 page (`PopopxH5Launcher`) mounts exactly once, here, and not beside the menu bar in the composer: the launcher
        // is a process-wide singleton holding one request, and `ComposeView` exists once per open conversation, so two live mounts
        // would each mirror that one request into their own `sheet(item:)` and race to present it. This position also keeps the page
        // out of `ContentView`'s presentation context — the one carrying the notices sheet and, since this round, the encrypted
        // channel page — where a third `.sheet` on the same view would have been dropped outright rather than queued.
        .popopxH5Launcher()
        .popopxTicketWebLauncher()
    }

    /// Unread count: recomputed on every change to `ChatModel.chats` (ChatModel.swift:408). The definition reuses the existing function
    /// `totalUnreadCountForAllUsers()` (ChatModel.swift:1187, see spec/state.md#totalUnreadCountForAllUsers):
    /// it takes the matching count from each conversation's `enableNtfs` (all / mentions only), then adds up `users[].unreadCount` for the identities that are not the current one.
    /// This file computes no second unread definition.
    private var unreadCount: Int { Self.tabBadgeCount(chatModel.totalUnreadCountForAllUsers()) }

    /// The per-chat counters can drift one step below zero (a read receipt racing a re-delivery),
    /// and a tab must render either a positive count or nothing at all — never "-1". The clamp
    /// lives here, at the single rendering site, not in the shared counter other screens read.
    static func tabBadgeCount(_ raw: Int) -> Int { max(0, raw) }

    private func tabLabel(_ tab: PopopxTab) -> some View {
        Label(tab.title, systemImage: tab.symbol)
            .labelStyle(.titleAndIcon)
            .font(.caption2.weight(.medium))
            .padding(.horizontal, 2)
    }
}

// MARK: - Messages tab tap relay

/// A tap counter the bottom bar writes and the Chats page reads.
///
/// SwiftUI's `TabView` reports only *changes* of the selection, so tapping the Messages tab while
/// it is already selected is invisible to the shell. The probe below turns that tap into a bump of
/// this counter; the Chats page remembers the last generation it handled and consumes anything
/// newer, including a bump that landed before the page first appeared.
@MainActor
final class PopopxChatsTabTapRelay: ObservableObject {
    static let shared = PopopxChatsTabTapRelay()

    @Published private(set) var generation = 0

    private init() {}

    func requestScroll() { generation += 1 }
}

/// The pure cycle behind "tap Messages → jump to the next unread conversation".
///
/// A tap advances to the next unread row in list order after `lastTarget` and wraps around at the
/// end; with nothing unread the walk resets to the top (`nil`).
enum PopopxUnreadScrollCycle {
    /// - Parameters:
    ///   - orderedIds: the visible row ids, top to bottom.
    ///   - unreadIds: the ids among them that carry an unread mark.
    ///   - lastTarget: the row the previous tap landed on; `nil` when the walk is at the top.
    /// - Returns: the row id this tap should land on, or `nil` when no visible row is unread
    ///   (the caller scrolls back to the top).
    static func nextTarget(orderedIds: [String], unreadIds: Set<String>, lastTarget: String?) -> String? {
        let unread = orderedIds.filter { unreadIds.contains($0) }
        guard !unread.isEmpty else { return nil }
        guard let lastTarget, let index = unread.firstIndex(of: lastTarget) else {
            return unread.first
        }
        return unread[(index + 1) % unread.count]
    }
}

/// Zero-sized carrier that finds the live `UITabBar` and hangs one non-consuming tap recogniser on
/// it. SwiftUI's `TabView` gives no callback when the already-selected tab is tapped, so the
/// recogniser runs alongside the system's own handling (simultaneous recognition, touches never
/// cancelled) and only reports taps that land on the bar's first item — the Messages tab.
struct PopopxChatsTabTapProbe: UIViewRepresentable {
    func makeUIView(context: Context) -> UIView {
        let view = ProbeView()
        view.isUserInteractionEnabled = false
        view.coordinator = context.coordinator
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        (uiView as? ProbeView)?.attach()
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    final class ProbeView: UIView {
        weak var coordinator: Coordinator?
        private var attempts = 0

        override func didMoveToWindow() {
            super.didMoveToWindow()
            attempts = 0
            attach()
        }

        func attach() {
            guard let coordinator, !coordinator.isAttached else { return }
            coordinator.attach(from: self)
            guard !coordinator.isAttached, attempts < 10 else { return }
            attempts += 1
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                self?.attach()
            }
        }
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        private weak var bar: UITabBar?

        /// True while a bar found earlier is still on screen; the probe then stops retrying.
        var isAttached: Bool { bar?.window != nil }

        func attach(from view: UIView) {
            guard let window = view.window else { return }
            guard let found = Self.firstTabBar(in: window), found !== bar else { return }
            bar = found
            let tap = UITapGestureRecognizer(target: self, action: #selector(handleTap(_:)))
            tap.cancelsTouchesInView = false
            tap.delegate = self
            found.addGestureRecognizer(tap)
        }

        @objc private func handleTap(_ gesture: UITapGestureRecognizer) {
            guard gesture.state == .ended, let bar = gesture.view as? UITabBar else { return }
            guard Self.isFirstItemTap(at: gesture.location(in: bar), in: bar) else { return }
            PopopxChatsTabTapRelay.shared.requestScroll()
        }

        func gestureRecognizer(
            _ gestureRecognizer: UIGestureRecognizer,
            shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer
        ) -> Bool { true }

        /// Whether `location` (in `bar`'s coordinates) falls on the bar's first tab item — the
        /// leftmost visible, item-sized `UIControl` descendant in LTR, the rightmost in RTL.
        /// Controls wider than half the bar are the bar's own background or platter, not items.
        static func isFirstItemTap(at location: CGPoint, in bar: UIView) -> Bool {
            guard bar.bounds.width > 0 else { return false }
            let rtl = bar.effectiveUserInterfaceLayoutDirection == .rightToLeft
            var best: (frame: CGRect, control: UIControl)?
            func walk(_ view: UIView) {
                for sub in view.subviews {
                    guard !sub.isHidden, sub.alpha > 0.01 else { continue }
                    if let control = sub as? UIControl {
                        let frame = control.convert(control.bounds, to: bar)
                        if frame.width > 0, frame.height > 0, frame.width <= bar.bounds.width * 0.5 {
                            let closer: Bool
                            if let best {
                                closer = rtl ? frame.midX > best.frame.midX : frame.midX < best.frame.midX
                            } else {
                                closer = true
                            }
                            if closer { best = (frame, control) }
                        }
                    }
                    walk(sub)
                }
            }
            walk(bar)
            guard let best else { return false }
            return best.frame.contains(location)
        }

        private static func firstTabBar(in window: UIWindow) -> UITabBar? {
            var found: UITabBar?
            func walk(_ view: UIView) {
                if found != nil { return }
                if let bar = view as? UITabBar {
                    found = bar
                    return
                }
                for sub in view.subviews { walk(sub) }
            }
            walk(window)
            return found
        }
    }
}

// MARK: - Bottom bar behaviour

private extension View {
    /// From iOS 26 the bottom bar collapses automatically while scrolling; the five-tab classic navigation needs it to keep standing.
    /// On 17 to 25 this API does not exist, and those versions had no collapsing behaviour anyway, so it returns unchanged.
    @ViewBuilder
    func popopxTabBarKept() -> some View {
        if #available(iOS 26.0, *) {
            self.tabBarMinimizeBehavior(.never)
        } else {
            self
        }
    }
}

// MARK: - Wording

enum PopopxMainTabCopy {
    static let chats = NSLocalizedString("Messages", comment: "")
    static let contacts = NSLocalizedString("Contacts", comment: "")
    static let discover = NSLocalizedString("Discover", comment: "")
    static let cabin = NSLocalizedString("Cabin", comment: "")
    static let me = NSLocalizedString("Me", comment: "")
}

// MARK: - Previews

struct MainTabView_Previews: PreviewProvider {
    static var previews: some View {
        MainTabView()
            .environmentObject(ChatModel.shared)
            .environmentObject(AppTheme.shared)
    }
}
