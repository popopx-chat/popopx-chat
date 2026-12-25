import XCTest
import SwiftUI
import UIKit
import AVFoundation
import CryptoKit
@testable import POPOPX
@testable import POPOPXChat
import PopopxMeshKit

final class SnapshotTests: XCTestCase {
    private var fixedQRCode: UIImage?

    override func setUp() async throws {
        fixedQRCode = await generateImage(previewQRLink, tintColor: UIColor(red: 0.023, green: 0.176, blue: 0.337, alpha: 1), errorLevel: "M")
        // previewScenes() builds every preview eagerly and WebRTCClient.swift:22 calls getChatCtrl()
        // while initializing, so the harness needs a controller before it can render anything.
        if !hasChatCtrl() { _ = chatMigrateInit() }
    }

    @MainActor
    // The 376 baselines under References/ are our own renders (regenerated 2026-11-12), which is what
    // References/ASSETS_LICENSE.md requires: SimpleX's screenshots are proprietary and allowed only in
    // an unmodified distribution. This target renders, it does not compare, so a green run says nothing
    // about them. SNAPSHOT_SIZE only picks the scenes and names the file - the scale itself comes from
    // the simulator's content size, so a run that does not set it first re-renders "large" 112 times.
    func testPreviews() throws {
        NSTimeZone.default = try XCTUnwrap(TimeZone(identifier: "UTC"))
        let env = ProcessInfo.processInfo.environment
        let dir = URL(fileURLWithPath: env["SNAPSHOT_DIR"] ?? NSTemporaryDirectory() + "snapshots", isDirectory: true)
        let size = env["SNAPSHOT_SIZE"] ?? "large"
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        ChatModel.shared.currentUser = User.sampleData
        BadgeModel.shared.set(userId: User.sampleData.userId, badgeState: nil)
        var index: [[String: Any]] = []
        for dark in [false, true] {
            let theme = snapshotTheme(dark)
            CurrentColors = theme
            for scene in previewScenes() where scene.allSizes || size == "large" {
                let themeName = dark ? "dark" : "light"
                let file = "\(scene.name)-\(themeName)-\(size).png"
                let image = try renderScene(scene, theme.toAppTheme(), dark: dark, fixedQRCode: fixedQRCode, in: windowScene)
                try XCTUnwrap(image.pngData()).write(to: dir.appendingPathComponent(file))
                index.append([
                    "scene": scene.name,
                    "theme": themeName,
                    "size": size,
                    "file": file,
                    "width": Int((image.size.width * image.scale).rounded()),
                    "height": Int((image.size.height * image.scale).rounded()),
                    "scale": image.scale,
                    "contentSizeCategory": UIApplication.shared.preferredContentSizeCategory.rawValue
                ])
            }
        }
        let data = try JSONSerialization.data(withJSONObject: index, options: [.prettyPrinted, .sortedKeys])
        try data.write(to: dir.appendingPathComponent("index-\(size).json"))
    }

    @MainActor
    func testFirstLayout() throws {
        NSTimeZone.default = try XCTUnwrap(TimeZone(identifier: "UTC"))
        let env = ProcessInfo.processInfo.environment
        let size = env["SNAPSHOT_SIZE"] ?? "large"
        let dir = layoutCheckDir(env)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        ChatModel.shared.currentUser = User.sampleData
        let theme = snapshotTheme(false)
        CurrentColors = theme
        let appTheme = theme.toAppTheme()
        let fixtures = SnapshotFixtures()
        var index: [[String: Any]] = []
        for terminal in [true, false] {
            let chats = [("direct", fixtures.overviewDirect(terminal: terminal)), ("group", fixtures.overviewGroup(terminal: terminal)), ("channel", fixtures.overviewChannel(terminal: terminal))]
            for (name, rows) in chats {
                let scene = "\(name)-\(terminal ? "terminal" : "classic")-\(size)"
                let scrollView = EndlessScrollView<MergedItem>(frame: .zero)
                let host = UIHostingController(rootView: ScrollRepresentable(scrollView: scrollView) { (i: Int, item: MergedItem) in
                    rows.row(i, item)
                        .environmentObject(ChatModel.shared)
                        .environmentObject(appTheme)
                })
                let window = UIWindow(windowScene: windowScene)
                window.overrideUserInterfaceStyle = .light
                window.rootViewController = host
                window.frame = windowScene.screen.bounds
                window.isHidden = false
                settle()
                scrollView.updateItems(rows.mergedItems.items)
                settle()
                let first = scrollView.listState.visibleItems.map { $0.view.frame.height }
                try XCTUnwrap(windowImage(window).pngData()).write(to: dir.appendingPathComponent("\(scene)-first.png"))
                scrollView.updateItems(rows.mergedItems.items, true)
                settle()
                let reloaded = scrollView.listState.visibleItems.map { $0.view.frame.height }
                try XCTUnwrap(windowImage(window).pngData()).write(to: dir.appendingPathComponent("\(scene)-reloaded.png"))
                window.isHidden = true
                window.rootViewController = nil
                index.append(["scene": scene, "first": first, "reloaded": reloaded])
                print("first layout \(scene): first \(first), reloaded \(reloaded)")
                XCTAssertEqual(first.count, reloaded.count, scene)
                for (a, b) in zip(first, reloaded) {
                    XCTAssertEqual(a, b, accuracy: 0.5, scene)
                }
            }
        }
        let data = try JSONSerialization.data(withJSONObject: index, options: [.prettyPrinted, .sortedKeys])
        try data.write(to: dir.appendingPathComponent("first-layout-\(size).json"))
    }

    @MainActor
    func testLayoutSwitch() throws {
        let env = ProcessInfo.processInfo.environment
        guard (env["SNAPSHOT_SIZE"] ?? "large") == "large" else { return }
        let dir = layoutCheckDir(env)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        ChatModel.shared.currentUser = User.sampleData
        let theme = snapshotTheme(false)
        CurrentColors = theme
        let appTheme = theme.toAppTheme()
        let sceneDelegate = SceneDelegate()
        let appearance = {
            UIHostingController(rootView: AppearanceSettings()
                .environmentObject(ChatModel.shared)
                .environmentObject(sceneDelegate)
                .environmentObject(appTheme))
        }
        chatLayoutDefault.set(.classic)
        let window = UIWindow(windowScene: windowScene)
        window.overrideUserInterfaceStyle = .light
        window.rootViewController = appearance()
        window.frame = windowScene.screen.bounds
        window.isHidden = false
        settle()
        try XCTUnwrap(windowImage(window).pngData()).write(to: dir.appendingPathComponent("appearance-1-classic.png"))
        chatLayoutDefault.set(.terminal)
        settle()
        try XCTUnwrap(windowImage(window).pngData()).write(to: dir.appendingPathComponent("appearance-2-terminal-switched.png"))
        window.rootViewController = appearance()
        settle()
        try XCTUnwrap(windowImage(window).pngData()).write(to: dir.appendingPathComponent("appearance-3-terminal-reopened.png"))
        chatLayoutDefault.set(.classic)
        settle()
        try XCTUnwrap(windowImage(window).pngData()).write(to: dir.appendingPathComponent("appearance-4-classic-switched.png"))
        window.isHidden = true
        window.rootViewController = nil
    }

    @MainActor
    func testTerminalSpacing() {
        let items = SnapshotFixtures().spacingItems()
        let p = terminalParagraphGap
        let rows = zip(items.dropFirst(), items).map { item, older in
            let sender = terminalItemShowsSender(item, older)
            let largeGap = !item.chatDir.sameDirection(older.chatDir) || item.meta.itemTs.timeIntervalSince(older.meta.itemTs) > 60
            return (sender: sender, gap: terminalRowGap(item, older, separated: false, largeGap: largeGap, hasSenderRow: sender), card: terminalItemStartsWithCard(item, revealed: true))
        }
        XCTAssertEqual(items.map(\.isOneLine), [false, true, true, true, true, true, true, false, true, true, false, true, false, false])
        XCTAssertEqual(rows.map { $0.sender }, [true, true, false, false, true, false, true, false, true, true, true, false, true])
        XCTAssertEqual(rows.map { $0.gap }, [p, p, 0, p, p, 0, p, p, p, p, p, p, p])
        XCTAssertEqual(rows.map { $0.card }, [false, false, false, false, false, false, false, false, false, true, true, true, false])
        XCTAssertEqual(items.suffix(2).map(terminalTextTopGap), [p, 0])
        let edges = SnapshotFixtures().spacingEdgeItems()
        XCTAssertEqual(edges.map { terminalItemStartsWithCard($0, revealed: true) }, [true, false, true, true])
        XCTAssertEqual(edges.suffix(3).map(terminalTextTopGap), [0, 0, 0])
        var unreacted = items[3]
        unreacted.reactions = []
        let rowHash = { (older: ChatItem) in ListItem(item: items[4], prevItem: items[5], nextItem: older, unreadBefore: 0).genHash(false, false) }
        XCTAssertNotEqual(rowHash(items[3]), rowHash(unreacted))
    }

    func testVoiceMessageTimeFormatting() {
        XCTAssertEqual(voiceMessageTime(90), "01:30")
        XCTAssertEqual(voiceMessageTime(3600), "01:00:00")
        XCTAssertEqual(voiceMessageTime(TimeInterval(Int.max)), "00:00")
        XCTAssertEqual(voiceMessageTime(.nan), "00:00")
        XCTAssertEqual(voiceMessageTime_(nil), "00:00")
        XCTAssertEqual(voiceMessageTime_(TimeInterval(Int.max)), "00:00")
    }
}

private func layoutCheckDir(_ env: [String: String]) -> URL {
    URL(fileURLWithPath: env["SNAPSHOT_DIR"] ?? NSTemporaryDirectory() + "snapshots", isDirectory: true)
        .deletingLastPathComponent()
        .appendingPathComponent("layout-checks", isDirectory: true)
}

private func windowImage(_ window: UIWindow) -> UIImage {
    let format = UIGraphicsImageRendererFormat.default()
    format.scale = 1
    format.preferredRange = .standard
    format.opaque = true
    return UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in
        _ = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
    }
}

private struct SnapshotScene {
    var name: String
    var height: CGFloat? = nil
    var allSizes: Bool
    var device: Bool
    var view: AnyView

    init<P: PreviewProvider>(_ preview: P.Type, allSizes: Bool = false, device: Bool = false) {
        name = String(describing: preview).replacingOccurrences(of: "_Previews", with: "")
        self.allSizes = allSizes
        self.device = device
        view = AnyView(preview.previews)
    }
}

private func previewScenes() -> [SnapshotScene] {
    [
        SnapshotScene(ActiveCallOverlay_Previews.self),
        SnapshotScene(AddChannelView_Previews.self, device: true),
        SnapshotScene(AddContactLearnMore_Previews.self),
        SnapshotScene(AddGroupMembersView_Previews.self),
        SnapshotScene(AddGroupView_Previews.self, device: true),
        SnapshotScene(AdvancedNetworkSettings_Previews.self, device: true),
        SnapshotScene(CallSettings_Previews.self, device: true),
        SnapshotScene(ChannelMembersView_Previews.self),
        SnapshotScene(ChannelRelaysView_Previews.self),
        SnapshotScene(ChatHelp_Previews.self),
        SnapshotScene(ChatInfoImage_Previews.self),
        SnapshotScene(ChatInfoToolbar_Previews.self),
        SnapshotScene(ChatInfoView_Previews.self, device: true),
        SnapshotScene(ChatItemForwardingView_Previews.self),
        SnapshotScene(ChatItemInfoView_Previews.self),
        SnapshotScene(ChatItemView_NonMsgContentDeleted_Previews.self, allSizes: true),
        SnapshotScene(ChatItemView_Previews.self, allSizes: true),
        SnapshotScene(ChatListNavLink_Previews.self),
        SnapshotScene(ChatListView_Previews.self),
        SnapshotScene(ChatPreviewView_Previews.self),
        SnapshotScene(ChatView_Previews.self, device: true),
        SnapshotScene(CIChatFeatureView_Previews.self, allSizes: true),
        SnapshotScene(CIEventView_Previews.self, allSizes: true),
        SnapshotScene(CIFeaturePreferenceView_Previews.self, allSizes: true),
        SnapshotScene(CIFileView_Previews.self, allSizes: true),
        SnapshotScene(CIGroupInvitationView_Previews.self, allSizes: true),
        SnapshotScene(CIInvalidJSONView_Previews.self, allSizes: true),
        SnapshotScene(CIMemberCreatedContactView_Previews.self, allSizes: true),
        SnapshotScene(CIMetaView_Previews.self, allSizes: true),
        SnapshotScene(CIVoiceView_Previews.self, allSizes: true),
        SnapshotScene(ClassicAvatars_Previews.self, allSizes: true),
        SnapshotScene(ClassicOverviewChannel_Previews.self),
        SnapshotScene(ClassicOverviewDirect_Previews.self),
        SnapshotScene(ClassicOverviewGroup_Previews.self),
        SnapshotScene(ClassicParagraphs_Previews.self, allSizes: true),
        SnapshotScene(ComposeVoiceView_Previews.self),
        SnapshotScene(ConnectDesktopView_Previews.self, device: true),
        SnapshotScene(ContactConnectionInfo_Previews.self),
        SnapshotScene(ContactConnectionView_Previews.self),
        SnapshotScene(ContactPreferencesView_Previews.self, device: true),
        SnapshotScene(ContactRequestView_Previews.self),
        SnapshotScene(ContextContactRequestActionsView_Previews.self),
        SnapshotScene(ContextItemView_Previews.self),
        SnapshotScene(ContextMemberContactActionsView_Previews.self),
        SnapshotScene(ContextPendingMemberActionsView_Previews.self),
        SnapshotScene(ContextProfilePickerView_Previews.self),
        SnapshotScene(CreateProfile_Previews.self, device: true),
        SnapshotScene(CreatePOPOPXAddress_Previews.self),
        SnapshotScene(CustomTimePicker_Previews.self),
        SnapshotScene(DatabaseEncryptionView_Previews.self, device: true),
        SnapshotScene(DatabaseErrorView_Previews.self),
        SnapshotScene(DatabaseView_Previews.self, device: true),
        SnapshotScene(DeletedItemView_Previews.self, allSizes: true),
        SnapshotScene(DetermineWidth_Previews.self),
        SnapshotScene(DeveloperView_Previews.self),
        SnapshotScene(EmojiItemView_Previews.self, allSizes: true),
        SnapshotScene(FramedCIVoiceView_Previews.self, allSizes: true),
        SnapshotScene(FramedItemView_Deleted_Previews.self, allSizes: true),
        SnapshotScene(FramedItemView_Edited_Previews.self, allSizes: true),
        SnapshotScene(FramedItemView_Previews.self, allSizes: true),
        SnapshotScene(GroupChatInfoView_Previews.self, device: true),
        SnapshotScene(GroupLinkView_Previews.self),
        SnapshotScene(GroupMemberInfoView_Previews.self, device: true),
        SnapshotScene(GroupPreferencesView_Previews.self, device: true),
        SnapshotScene(GroupProfileView_Previews.self, device: true),
        SnapshotScene(GroupWelcomeView_Previews.self),
        SnapshotScene(IncognitoHelp_Previews.self),
        SnapshotScene(IncomingCallView_Previews.self),
        SnapshotScene(IntegrityErrorItemView_Previews.self, allSizes: true),
        SnapshotScene(LargeLinkPreview_Previews.self, allSizes: true),
        SnapshotScene(LocalAuthView_Previews.self),
        SnapshotScene(MarkdownHelp_Previews.self),
        SnapshotScene(MarkedDeletedItemView_Previews.self, allSizes: true),
        SnapshotScene(MemberAdmissionView_Previews.self),
        SnapshotScene(MemberSupportChatToolbar_Previews.self),
        SnapshotScene(MemberSupportView_Previews.self),
        SnapshotScene(MigrateToDevice_Previews.self, device: true),
        SnapshotScene(MigrateToGroupView_Previews.self),
        SnapshotScene(MsgContentView_Previews.self, allSizes: true),
        SnapshotScene(NativeTextEditor_Previews.self),
        SnapshotScene(NetworkServersView_Previews.self),
        SnapshotScene(NewChatMenuButton_Previews.self),
        SnapshotScene(NewFeaturesView_Previews.self),
        SnapshotScene(NewServerView_Previews.self),
        SnapshotScene(NotificationsModeView_Previews.self, device: true),
        SnapshotScene(NotificationsView_Previews.self),
        SnapshotScene(OnboardingConditionsView_Previews.self),
        SnapshotScene(OnboardingStepsView_Previews.self),
        SnapshotScene(OneHandUICard_Previews.self),
        SnapshotScene(OperatorView_Previews.self),
        SnapshotScene(PasscodeEntry_Previews.self),
        SnapshotScene(PasscodeViewView_Previews.self),
        SnapshotScene(PreferencesView_Previews.self),
        SnapshotScene(PrivacySettings_Previews.self),
        SnapshotScene(ProfileImage_Previews.self),
        SnapshotScene(ProfilePrivacyView_Previews.self, device: true),
        SnapshotScene(ProtocolServerView_Previews.self),
        SnapshotScene(QRCode_Previews.self),
        SnapshotScene(RTCServers_Previews.self),
        SnapshotScene(ScanCodeView_Previews.self),
        SnapshotScene(ScanProtocolServer_Previews.self),
        SnapshotScene(SecondaryChatView_Previews.self),
        SnapshotScene(SendMessageView_Previews.self),
        SnapshotScene(SetAppPasscodeView_Previews.self),
        SnapshotScene(SetDeliveryReceiptsView_Previews.self),
        SnapshotScene(SettingsView_Previews.self, device: true),
        SnapshotScene(POPOPXInfo_Previews.self, device: true),
        SnapshotScene(PopopxChatFilterBar_Previews.self),
        SnapshotScene(SmallLinkPreview_Previews.self),
        SnapshotScene(SupportPOPOPXBanner_Previews.self),
        SnapshotScene(TerminalAvatars_Previews.self, allSizes: true),
        SnapshotScene(TerminalMedia_Previews.self),
        SnapshotScene(TerminalNames_Previews.self, allSizes: true),
        SnapshotScene(TerminalOverviewChannel_Previews.self),
        SnapshotScene(TerminalOverviewDirect_Previews.self),
        SnapshotScene(TerminalOverviewGroup_Previews.self),
        SnapshotScene(TerminalQuoteThumbnail_Previews.self, allSizes: true),
        SnapshotScene(TerminalRightToLeft_Previews.self),
        SnapshotScene(TerminalRuleOnly_Previews.self, allSizes: true),
        SnapshotScene(TerminalSpacing_Previews.self, allSizes: true),
        SnapshotScene(UserAddressLearnMore_Previews.self),
        SnapshotScene(UserAddressView_Previews.self),
        SnapshotScene(UserPicker_Previews.self),
        SnapshotScene(VerifyCodeView_Previews.self, device: true),
        SnapshotScene(VersionView_Previews.self),
        SnapshotScene(WhyPOPOPX_Previews.self),
        SnapshotScene(YourServersView_Previews.self)
    ]
}

private func snapshotTheme(_ dark: Bool) -> ThemeManager.ActiveTheme {
    let base: DefaultTheme = dark ? .DARK : .LIGHT
    return ThemeManager.ActiveTheme(
        name: base.themeName,
        base: base,
        colors: (dark ? DarkColorPalette : LightColorPalette).clone(),
        appColors: (dark ? DarkColorPaletteApp : LightColorPaletteApp).clone(),
        wallpaper: AppWallpaper(background: nil, tint: nil, type: .empty)
    )
}

private let previewQRLink = "https://smp1.example.invalid/a#preview-contact-key-for-snapshot-tests"

@MainActor
private func renderScene(_ scene: SnapshotScene, _ theme: AppTheme, dark: Bool, fixedQRCode: UIImage?, in windowScene: UIWindowScene) throws -> UIImage {
    let screen = windowScene.screen
    let width = screen.bounds.width
    let root = VStack(spacing: 0) { scene.view }
        .environmentObject(ChatModel.shared)
        .environmentObject(theme)
        .environment(\.fixedQRCode, fixedQRCode)
        .frame(width: width, height: scene.height)
    let host = UIHostingController(rootView: AnyView(root))
    if #available(iOS 16.4, *) {
        host.safeAreaRegions = scene.device ? .container : []
    }
    let window = UIWindow(windowScene: windowScene)
    window.overrideUserInterfaceStyle = dark ? .dark : .light
    window.rootViewController = host
    window.frame = CGRect(x: 0, y: 0, width: width, height: scene.height ?? screen.bounds.height)
    window.isHidden = false
    settle()
    if scene.height == nil && !scene.device {
        for _ in 0..<2 {
            let fit = host.sizeThatFits(in: CGSize(width: width, height: .greatestFiniteMagnitude))
            let fill = host.sizeThatFits(in: screen.bounds.size)
            window.frame = CGRect(x: 0, y: 0, width: width, height: ceil(max(fit.height, fill.height)))
            settle()
        }
    }
    window.endEditing(true)
    removeAnimations(window.layer)
    let format = UIGraphicsImageRendererFormat.default()
    format.scale = 1
    format.preferredRange = .standard
    format.opaque = true
    let image = UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in
        _ = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        if scene.device {
            drawStatusBar(dark: dark)
        }
    }
    window.isHidden = true
    window.rootViewController = nil
    return image
}

private func drawStatusBar(dark: Bool) {
    let color: UIColor = dark ? .white : .black
    let time = NSAttributedString(string: "9:41", attributes: [.font: UIFont.systemFont(ofSize: 17, weight: .semibold), .foregroundColor: color])
    let timeSize = time.size()
    time.draw(at: CGPoint(x: 74 - timeSize.width / 2, y: 32.5 - timeSize.height / 2))
    let icons = [
        ("cellularbars", CGRect(x: 288.5, y: 26.5, width: 19, height: 12)),
        ("wifi", CGRect(x: 315, y: 26.5, width: 17, height: 12)),
        ("battery.100", CGRect(x: 339.5, y: 26, width: 27, height: 13))
    ]
    for (symbol, box) in icons {
        let icon = UIImage(systemName: symbol)!.withTintColor(color, renderingMode: .alwaysOriginal)
        icon.draw(in: AVMakeRect(aspectRatio: icon.size, insideRect: box))
    }
}

private func removeAnimations(_ layer: CALayer) {
    layer.removeAllAnimations()
    layer.sublayers?.forEach(removeAnimations)
}

private func settle() {
    RunLoop.main.run(until: Date().addingTimeInterval(0.6))
}

struct TerminalNames_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().names()
    }
}

struct TerminalQuoteThumbnail_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().quoteThumbnail()
    }
}

struct TerminalMedia_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().media()
    }
}

struct TerminalRightToLeft_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().rightToLeft()
    }
}

struct TerminalRuleOnly_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().ruleOnly()
    }
}

struct TerminalSpacing_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().spacing()
    }
}

struct TerminalAvatars_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().avatars(terminal: true)
    }
}

struct ClassicAvatars_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().avatars(terminal: false)
    }
}

struct TerminalOverviewDirect_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().overviewDirect(terminal: true)
    }
}

struct ClassicOverviewDirect_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().overviewDirect(terminal: false)
    }
}

struct TerminalOverviewGroup_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().overviewGroup(terminal: true)
    }
}

struct ClassicOverviewGroup_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().overviewGroup(terminal: false)
    }
}

struct TerminalOverviewChannel_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().overviewChannel(terminal: true)
    }
}

struct ClassicOverviewChannel_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().overviewChannel(terminal: false)
    }
}

struct ClassicParagraphs_Previews: PreviewProvider {
    static var previews: some View {
        SnapshotFixtures().paragraphs()
    }
}

private struct ChatRows: View {
    @EnvironmentObject var theme: AppTheme
    let chat: Chat
    let im: ItemsModel
    let mergedItems: MergedItems
    let terminal: Bool
    var selected: Set<Int64>? = nil

    private var width: CGFloat {
        UIScreen.main.bounds.width
    }

    var body: some View {
        let wallpaperImage = theme.wallpaper.type.image
        let wallpaperType = theme.wallpaper.type
        let backgroundColor = theme.wallpaper.background ?? wallpaperType.defaultBackgroundColor(theme.base, theme.colors.background)
        let tintColor = theme.wallpaper.tint ?? wallpaperType.defaultTintColor(theme.base)
        let items = mergedItems.items
        VStack(spacing: 0) {
            ForEach(Array(items.indices.reversed()), id: \.self) { index in
                row(index, items[index]).fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, 8)
        .frame(width: width)
        .background {
            if terminal {
                backgroundColor
            } else if let wallpaperImage {
                Color.clear.modifier(ChatViewBackground(image: wallpaperImage, imageType: wallpaperType, background: backgroundColor, tint: tintColor))
            } else {
                theme.colors.background
            }
        }
    }

    func row(_ index: Int, _ mergedItem: MergedItem) -> some View {
        let ci = switch mergedItem {
        case let .single(item, _, _): item.item
        case let .grouped(items, _, _, _, _, _, _, _): items.boxedValue.last!.item
        }
        return ChatView.ChatItemWithMenu(
            im: im,
            chat: chat,
            index: index,
            isLastItem: index == mergedItems.items.count - 1,
            chatItem: ci,
            scrollToItem: { _ in },
            scrollToItemId: .constant(nil),
            merged: mergedItem,
            olderRow: mergedItems.items.indices.contains(index + 1) ? mergedItems.items[index + 1] : nil,
            listWidth: width,
            maxWidth: rowMaxWidth(ci, mergedItem, chat.chatInfo, width),
            channelTable: PopopxBubbleChannelTable(channels: [:]),
            composeState: .constant(ComposeState()),
            selectedMember: .constant(nil),
            showChatInfoSheet: .constant(false),
            revealedItems: .constant([]),
            selectedChatItems: .constant(selected),
            forwardedChatItems: .constant([]),
            searchText: .constant(""),
            contentFilter: .constant(nil),
            closeKeyboardAndRun: { $0() },
            recognizeSchedule: { _ in }
        )
        .environment(\.terminalLayout, terminal)
    }
}

private func rowMaxWidth(_ ci: ChatItem, _ merged: MergedItem, _ cInfo: ChatInfo, _ width: CGFloat) -> CGFloat {
    let voiceNoFrame = ci.content.msgContent?.isVoice == true && ci.content.text.count == 0 && ci.quotedItem == nil && ci.meta.itemForwarded == nil
    let channelReceived = !ci.chatDir.sent && cInfo.isChannel
    let channelReceivedNoAvatar = channelReceived && !showsAvatar(merged.newest().item, merged.oldest().nextItem)
    let avatarColumn = scaledMemberImageSize(DynamicTypeSize(UIApplication.shared.preferredContentSizeCategory) ?? .large) + 8
    return cInfo.chatType == .group
    ? channelReceivedNoAvatar
    ? width - 26
    : voiceNoFrame || channelReceived
    ? (width - 28) - avatarColumn
    : (width - 28) * 0.84 - avatarColumn
    : voiceNoFrame
    ? (width - 32)
    : (width - 32) * 0.84
}

private func showsAvatar(_ current: ChatItem, _ older: ChatItem?) -> Bool {
    let oldIsGroupRcv = switch older?.chatDir {
    case .groupRcv: true
    case .channelRcv: true
    default: false
    }
    let sameMember = switch (older?.chatDir, current.chatDir) {
    case let (.groupRcv(oldMember), .groupRcv(member)): oldMember.memberId == member.memberId
    case (.channelRcv, .channelRcv): true
    default: false
    }
    return switch current.chatDir {
    case .groupRcv, .channelRcv: older == nil || !oldIsGroupRcv || !sameMember
    default: false
    }
}

private func imageBase64(_ color: UIColor, _ size: CGSize) -> String {
    let format = UIGraphicsImageRendererFormat.default()
    format.scale = 1
    let image = UIGraphicsImageRenderer(size: size, format: format).image { ctx in
        color.setFill()
        ctx.fill(CGRect(origin: .zero, size: size))
        UIColor.white.withAlphaComponent(0.4).setFill()
        ctx.cgContext.fillEllipse(in: CGRect(x: size.width * 0.55, y: size.height * 0.15, width: size.height * 0.4, height: size.height * 0.4))
    }
    return "data:image/jpg;base64," + (image.jpegData(compressionQuality: 0.8)?.base64EncodedString() ?? "")
}

private final class SnapshotFixtures {
    private var nextId: Int64 = 1
    let photo = imageBase64(UIColor(red: 0.2, green: 0.4, blue: 0.8, alpha: 1), CGSize(width: 120, height: 80))
    let landscape = imageBase64(UIColor(red: 0.25, green: 0.55, blue: 0.35, alpha: 1), CGSize(width: 320, height: 200))
    let alice: GroupMember
    let bob: GroupMember
    let carol: GroupMember
    let team: GroupInfo
    let news: GroupInfo
    let contact: Contact
    private let markdown: [String: ParsedMarkdown] = [
        "https://popopx.chat": ParsedMarkdown(formattedText: [
            FormattedText(text: "https://popopx.chat", format: .uri)
        ]),
        "---": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "---", format: .markup(token: .ruleMark))
            ],
            markdownBlocks: [
                .rule(mark: SegmentRange(from: 0, to: 1))
            ]
        ),
        "Hi! Did you see the **new release**?": ParsedMarkdown(formattedText: [
            FormattedText(text: "Hi! Did you see the "),
            FormattedText(text: "new release", format: .bold(singleStar: false)),
            FormattedText(text: "?")
        ]),
        "Yes, *great* changes 🎉": ParsedMarkdown(formattedText: [
            FormattedText(text: "Yes, "),
            FormattedText(text: "great", format: .bold(singleStar: true)),
            FormattedText(text: " changes 🎉")
        ]),
        "# Release notes\n- terminal layout\n- `code` blocks\n\n> quoted line": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "# ", format: .markup(token: .headingMark(level: 1))),
                FormattedText(text: "Release notes"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "- ", format: .markup(token: .listMark(number: nil))),
                FormattedText(text: "terminal layout"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "- ", format: .markup(token: .listMark(number: nil))),
                FormattedText(text: "code", format: .snippet),
                FormattedText(text: " blocks"),
                FormattedText(text: "\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 2))),
                FormattedText(text: "> ", format: .markup(token: .quoteMark)),
                FormattedText(text: "quoted line")
            ],
            markdownBlocks: [
                .heading(level: 1, content: SegmentRange(from: 1, to: 2)),
                .list(items: [
                    ListEntry(number: nil, content: SegmentRange(from: 4, to: 5), items: []),
                    ListEntry(number: nil, content: SegmentRange(from: 7, to: 9), items: [])
                ]),
                .quote(content: SegmentRange(from: 11, to: 12))
            ]
        ),
        "### Gaps\n\none empty line above\n\n\ntwo empty lines above\n\n### After one empty line\n- list entry\n\n- after one empty line\n\n": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "### ", format: .markup(token: .headingMark(level: 3))),
                FormattedText(text: "Gaps"),
                FormattedText(text: "\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 2))),
                FormattedText(text: "one empty line above"),
                FormattedText(text: "\n\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 3))),
                FormattedText(text: "two empty lines above"),
                FormattedText(text: "\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 2))),
                FormattedText(text: "### ", format: .markup(token: .headingMark(level: 3))),
                FormattedText(text: "After one empty line"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "- ", format: .markup(token: .listMark(number: nil))),
                FormattedText(text: "list entry"),
                FormattedText(text: "\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 2))),
                FormattedText(text: "- ", format: .markup(token: .listMark(number: nil))),
                FormattedText(text: "after one empty line"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak))
            ],
            markdownBlocks: [
                .heading(level: 3, content: SegmentRange(from: 1, to: 2)),
                .paragraph(content: SegmentRange(from: 3, to: 4)),
                .paragraph(content: SegmentRange(from: 5, to: 6)),
                .heading(level: 3, content: SegmentRange(from: 8, to: 9)),
                .list(items: [
                    ListEntry(number: nil, content: SegmentRange(from: 11, to: 12), items: []),
                    ListEntry(number: nil, content: SegmentRange(from: 14, to: 15), items: [])
                ])
            ]
        ),
        "first part\n\nafter one empty line\n\n\nafter two empty lines": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "first part"),
                FormattedText(text: "\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 2))),
                FormattedText(text: "after one empty line"),
                FormattedText(text: "\n\n\n", format: .markup(token: .paragraphBreak(lineBreaks: 3))),
                FormattedText(text: "after two empty lines")
            ],
            markdownBlocks: [
                .paragraph(content: SegmentRange(from: 0, to: 1)),
                .paragraph(content: SegmentRange(from: 2, to: 3)),
                .paragraph(content: SegmentRange(from: 4, to: 5))
            ]
        ),
        "\nlinks to a scam site": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "\n", format: .markup(token: .paragraphBreak(lineBreaks: 1))),
                FormattedText(text: "links to a scam site")
            ],
            markdownBlocks: [
                .paragraph(content: SegmentRange(from: 1, to: 2))
            ]
        ),
        "\nafter an empty line": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "\n", format: .markup(token: .paragraphBreak(lineBreaks: 1))),
                FormattedText(text: "after an empty line")
            ],
            markdownBlocks: [
                .paragraph(content: SegmentRange(from: 1, to: 2))
            ]
        ),
        "  \nafter a line of spaces": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "  \n", format: .markup(token: .paragraphBreak(lineBreaks: 1))),
                FormattedText(text: "after a line of spaces")
            ],
            markdownBlocks: [
                .paragraph(content: SegmentRange(from: 1, to: 2))
            ]
        ),
        "Plan for today:\n1. review\n2. **release**": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "Plan for today:"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "1. ", format: .markup(token: .listMark(number: "1."))),
                FormattedText(text: "review"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "2. ", format: .markup(token: .listMark(number: "2."))),
                FormattedText(text: "release", format: .bold(singleStar: false))
            ],
            markdownBlocks: [
                .paragraph(content: SegmentRange(from: 0, to: 1)),
                .list(items: [
                    ListEntry(number: "1.", content: SegmentRange(from: 3, to: 4), items: []),
                    ListEntry(number: "2.", content: SegmentRange(from: 6, to: 7), items: [])
                ])
            ]
        ),
        "**Version 7.1** is out": ParsedMarkdown(formattedText: [
            FormattedText(text: "Version 7.1", format: .bold(singleStar: false)),
            FormattedText(text: " is out")
        ]),
        "## What's new\n- terminal layout\n- faster sync": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "## ", format: .markup(token: .headingMark(level: 2))),
                FormattedText(text: "What's new"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "- ", format: .markup(token: .listMark(number: nil))),
                FormattedText(text: "terminal layout"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "- ", format: .markup(token: .listMark(number: nil))),
                FormattedText(text: "faster sync")
            ],
            markdownBlocks: [
                .heading(level: 2, content: SegmentRange(from: 1, to: 2)),
                .list(items: [
                    ListEntry(number: nil, content: SegmentRange(from: 4, to: 5), items: []),
                    ListEntry(number: nil, content: SegmentRange(from: 7, to: 8), items: [])
                ])
            ]
        ),
        "run this one first:\n```\nnpm run publish\n```": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "run this one first:"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "```", format: .markup(token: .fenceMark(language: nil))),
                FormattedText(text: "\n", format: .markup(token: .hardBreak)),
                FormattedText(text: "npm run publish"),
                FormattedText(text: "\n", format: .markup(token: .hardBreak)),
                FormattedText(text: "```", format: .markup(token: .fenceMark(language: nil)))
            ],
            markdownBlocks: [
                .paragraph(content: SegmentRange(from: 0, to: 1)),
                .codeBlock(language: nil, content: SegmentRange(from: 4, to: 5))
            ]
        ),
        "# מה חדש\nגרסה חדשה של האפליקציה\n## תכונות\n| שינוי |\n|---|": ParsedMarkdown(
            formattedText: [
                FormattedText(text: "# ", format: .markup(token: .headingMark(level: 1))),
                FormattedText(text: "מה חדש"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "גרסה חדשה של האפליקציה"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "## ", format: .markup(token: .headingMark(level: 2))),
                FormattedText(text: "תכונות"),
                FormattedText(text: "\n", format: .markup(token: .lineBreak)),
                FormattedText(text: "| ", format: .markup(token: .rowMark)),
                FormattedText(text: "שינוי"),
                FormattedText(text: " |", format: .markup(token: .cellMark)),
                FormattedText(text: "\n", format: .markup(token: .hardBreak)),
                FormattedText(text: "|---|", format: .markup(token: .delimiterRow(columns: [.none])))
            ],
            markdownBlocks: [
                .heading(level: 1, content: SegmentRange(from: 1, to: 2)),
                .paragraph(content: SegmentRange(from: 3, to: 4)),
                .heading(level: 2, content: SegmentRange(from: 6, to: 7)),
                .table(columns: [.none], header: [SegmentRange(from: 9, to: 10)], rows: [])
            ]
        )
    ]

    init() {
        alice = Self.member(2, "alice", .admin, image: imageBase64(UIColor(red: 0.85, green: 0.45, blue: 0.3, alpha: 1), CGSize(width: 64, height: 64)))
        bob = Self.member(3, "bob", .member)
        carol = Self.member(4, "carol", .member, image: imageBase64(UIColor(red: 0.55, green: 0.35, blue: 0.75, alpha: 1), CGSize(width: 64, height: 64)))
        team = Self.group(1, "team", channel: false)
        news = Self.group(2, "SimpleX news", channel: true)
        var c = Contact.sampleData
        c.profile = LocalProfile(profileId: 2, displayName: "bob", fullName: "", localAlias: "")
        c.localDisplayName = "bob"
        contact = c
    }

    private static func member(_ id: Int64, _ name: String, _ role: GroupMemberRole, image: String? = nil) -> GroupMember {
        var m = GroupMember.sampleData
        m.groupMemberId = id
        m.memberId = "member-\(id)"
        m.memberRole = role
        m.localDisplayName = name
        m.memberProfile = LocalProfile(profileId: id, displayName: name, fullName: "", image: image, localAlias: "")
        return m
    }

    private static func group(_ id: Int64, _ name: String, channel: Bool) -> GroupInfo {
        var g = GroupInfo.sampleData
        g.groupId = id
        g.localDisplayName = name
        g.groupProfile = GroupProfile(displayName: name, fullName: "")
        if channel {
            g.useRelays = true
            g.groupProfile.publicGroup = PublicGroupProfile(groupType: .channel, groupLink: "", publicGroupId: "channel-\(id)")
        }
        g.membership = member(99, "me", .member)
        return g
    }

    private func id() -> Int64 {
        nextId += 1
        return nextId
    }

    private func ts(_ minutes: Double) -> Date {
        previewDate.addingTimeInterval(minutes * 60)
    }

    private func msg(_ dir: CIDirection, _ text: String, _ minutes: Double, quote: CIQuote? = nil, reactions: [CIReactionCount] = [], content: MsgContent? = nil, file: CIFile? = nil) -> ChatItem {
        let parsed = markdown[text]
        let mc = content ?? .text(text)
        return ChatItem(
            chatDir: dir,
            meta: CIMeta.getSample(id(), ts(minutes), text, dir.sent ? .sndSent(sndProgress: .complete) : .rcvRead),
            content: dir.sent ? .sndMsgContent(msgContent: mc) : .rcvMsgContent(msgContent: mc),
            formattedText: parsed?.formattedText,
            markdownBlocks: parsed?.markdownBlocks,
            quotedItem: quote,
            reactions: reactions,
            file: file
        )
    }

    private func event(_ dir: CIDirection, _ content: CIContent, _ minutes: Double) -> ChatItem {
        ChatItem(chatDir: dir, meta: CIMeta.getSample(id(), ts(minutes), content.text, .rcvRead), content: content)
    }

    private func quote(_ dir: CIDirection?, _ text: String, image: String? = nil) -> CIQuote {
        let parsed = markdown[text]
        return CIQuote(
            chatDir: dir,
            itemId: 1,
            sentAt: ts(-300),
            content: image.map { .image(text: text, image: $0) } ?? .text(text),
            formattedText: parsed?.formattedText,
            markdownBlocks: parsed?.markdownBlocks
        )
    }

    private func reaction(_ emoji: MREmojiChar, _ count: Int, mine: Bool = false) -> CIReactionCount {
        CIReactionCount(reaction: .emoji(emoji: emoji), userReacted: mine, totalReacted: count)
    }

    private func imageFile(_ name: String) -> CIFile {
        CIFile.getSample(fileId: id(), fileName: name, fileSize: 184_320, filePath: nil, fileStatus: .rcvInvitation)
    }

    private func chatRows(_ chatInfo: ChatInfo, _ items: [ChatItem], terminal: Bool, selected: Set<Int64>? = nil) -> ChatRows {
        let im = ItemsModel(secondaryIMFilter: nil)
        im.reversedChatItems = items.reversed()
        let merged = MergedItems.create(im, [])
        return ChatRows(chat: Chat(chatInfo: chatInfo), im: im, mergedItems: merged, terminal: terminal, selected: selected)
    }

    private var direct: ChatInfo { .direct(contact: contact) }
    private var teamChat: ChatInfo { .group(groupInfo: team, groupChatScope: nil) }
    private var newsChat: ChatInfo { .group(groupInfo: news, groupChatScope: nil) }

    func names() -> some View {
        chatRows(teamChat, [
            msg(.groupRcv(groupMember: alice), "Hi everyone, the build is green.", -30),
            msg(.groupRcv(groupMember: alice), "Release notes are in the channel.", -29),
            msg(.groupRcv(groupMember: bob), "Great, thanks!", -20, quote: quote(.groupRcv(groupMember: alice), "Hi everyone, the build is green.")),
            msg(.groupSnd, "I will check the release notes today.", -10)
        ], terminal: true)
    }

    func quoteThumbnail() -> some View {
        chatRows(direct, [
            msg(.directRcv, "nice", -10, quote: quote(.directSnd, "photo", image: photo)),
            msg(.directRcv, "a longer reply that wraps over two lines in the terminal row below the quote with the image", -9, quote: quote(.directSnd, "a long caption of the quoted image that wraps over more than one line of the quote", image: photo)),
            msg(.directRcv, "ok", -8, quote: quote(.directRcv, "", image: photo)),
            msg(.directRcv, "a reply wider than the quote above it, so that the quote is narrower than the item", -7, quote: quote(.directSnd, "photo", image: photo)),
            msg(.directRcv, "a reply a bit wider than its quote", -6, quote: quote(.directSnd, "photo", image: photo))
        ], terminal: true)
    }

    func media() -> some View {
        let link = MsgContent.link(text: "https://popopx.chat", preview: LinkPreview(uri: "https://popopx.chat", title: "SimpleX Chat: private and secure messenger without any user IDs", image: landscape))
        return VStack(spacing: 0) {
            chatRows(direct, [
                msg(.directRcv, "https://popopx.chat", -20, content: link)
            ], terminal: true)
            chatRows(newsChat, [
                msg(.channelRcv, "Links and videos", -12),
                msg(.channelRcv, "https://popopx.chat", -11, content: link),
                msg(.channelRcv, "", -10, content: .video(text: "", image: landscape, duration: 42), file: CIFile.getSample(fileId: id(), fileName: "video.mp4", fileSize: 1_048_576, filePath: nil, fileStatus: .rcvInvitation))
            ], terminal: true)
            chatRows(newsChat, [
                msg(.channelRcv, "Selected post", -5, content: .image(text: "Selected post", image: landscape), file: imageFile("post.jpg"))
            ], terminal: true, selected: [])
        }
    }

    func rightToLeft() -> some View {
        chatRows(direct, [
            msg(.directRcv, "# מה חדש\nגרסה חדשה של האפליקציה\n## תכונות\n| שינוי |\n|---|", -10)
        ], terminal: true)
    }

    func ruleOnly() -> some View {
        chatRows(direct, [
            msg(.directRcv, "---", -10),
            msg(.directRcv, "---", -9, quote: quote(.directSnd, "a quoted message that is much wider than the rule")),
            msg(.directRcv, "---", -8, content: .report(text: "---", reason: .spam))
        ], terminal: true)
    }

    func avatars(terminal: Bool) -> some View {
        chatRows(teamChat, [
            msg(.groupRcv(groupMember: alice), "Morning! Who is joining the call?", -40),
            msg(.groupRcv(groupMember: bob), "I am", -38),
            msg(.groupRcv(groupMember: bob), "Starting in 5 minutes", -37),
            msg(.groupRcv(groupMember: carol), "Count me in, a bit late", -35),
            msg(.groupSnd, "Great", -30)
        ], terminal: terminal)
    }

    func spacingItems() -> [ChatItem] {
        [
            event(.groupRcv(groupMember: carol), .rcvGroupEvent(rcvGroupEvent: .memberConnected), -130),
            msg(.groupRcv(groupMember: alice), "Welcome, carol!", -120),
            msg(.groupRcv(groupMember: carol), "Thanks! Glad to be here", -118),
            msg(.groupRcv(groupMember: carol), "ok", -118 + 20.0 / 60, reactions: [reaction(.heart, 2)]),
            msg(.groupRcv(groupMember: carol), "one question", -118 + 40.0 / 60),
            msg(.groupRcv(groupMember: bob), "I pushed the release build, please check it on your phones", -105),
            msg(.groupRcv(groupMember: bob), "done", -104.5),
            msg(.groupRcv(groupMember: alice), "first part\n\nafter one empty line\n\n\nafter two empty lines", -90),
            msg(.groupRcv(groupMember: alice), "and one more thing", -89.5),
            msg(.groupRcv(groupMember: alice), "after a pause of eight minutes", -81.5),
            msg(.groupRcv(groupMember: bob), "", -80, reactions: [reaction(.heart, 2)], content: .image(text: "", image: landscape), file: imageFile("view.jpg")),
            msg(.groupSnd, "👍", -79),
            msg(.groupSnd, "nice view", -78.5, quote: quote(.groupRcv(groupMember: bob), "", image: landscape)),
            msg(.groupRcv(groupMember: carol), "run this one first:\n```\nnpm run publish\n```", -70, reactions: [reaction(.thumbsup, 1)])
        ]
    }

    func spacing() -> some View {
        chatRows(teamChat, spacingItems(), terminal: true)
    }

    func paragraphs() -> some View {
        let text = "first part\n\nafter one empty line\n\n\nafter two empty lines"
        var oneText = msg(.directRcv, text, -9)
        oneText.formattedText = nil
        oneText.markdownBlocks = nil
        return chatRows(direct, [msg(.directRcv, text, -10), oneText], terminal: false)
    }

    func spacingEdgeItems() -> [ChatItem] {
        let reported = quote(.groupRcv(groupMember: alice), "Welcome, carol!")
        return [
            msg(.groupRcv(groupMember: bob), "👍", -10, content: .unknown(type: "sticker", text: "👍")),
            msg(.groupSnd, "\nlinks to a scam site", -9, quote: reported, content: .report(text: "\nlinks to a scam site", reason: .spam)),
            msg(.groupSnd, "\nafter an empty line", -8, quote: reported),
            msg(.groupSnd, "  \nafter a line of spaces", -7, quote: reported)
        ]
    }

    func overviewDirect(terminal: Bool) -> ChatRows {
        chatRows(direct, [
            event(.directRcv, .rcvChatFeature(feature: .voice, enabled: FeatureEnabled(forUser: true, forContact: true), param: nil), -120),
            msg(.directRcv, "Hi! Did you see the **new release**?", -60),
            msg(.directSnd, "Yes, *great* changes 🎉", -58, reactions: [reaction(.thumbsup, 1)]),
            msg(.directRcv, "# Release notes\n- terminal layout\n- `code` blocks\n\n> quoted line", -50),
            msg(.directRcv, "### Gaps\n\none empty line above\n\n\ntwo empty lines above\n\n### After one empty line\n- list entry\n\n- after one empty line\n\n", -48),
            msg(.directSnd, "Thanks for the summary", -45, quote: quote(.directRcv, "Release notes")),
            msg(.directRcv, "", -40, content: .image(text: "", image: landscape), file: imageFile("photo.jpg")),
            msg(.directRcv, "", -35, content: .file(""), file: CIFile.getSample(fileId: id(), fileName: "report.pdf", fileSize: 245_760, filePath: nil, fileStatus: .rcvInvitation)),
            msg(.directSnd, "", -30, content: .voice(text: "", duration: 12), file: CIFile.getSample(fileId: id(), fileName: "voice.m4a", fileSize: 20_480, filePath: nil, fileStatus: .sndComplete))
        ], terminal: terminal)
    }

    func overviewGroup(terminal: Bool) -> ChatRows {
        chatRows(teamChat, [
            event(.groupRcv(groupMember: carol), .rcvGroupEvent(rcvGroupEvent: .memberConnected), -130),
            msg(.groupRcv(groupMember: alice), "Welcome, carol!", -120, reactions: [reaction(.heart, 2, mine: true)]),
            msg(.groupRcv(groupMember: carol), "Thanks! Glad to be here", -118),
            msg(.groupRcv(groupMember: bob), "", -100, content: .image(text: "", image: landscape), file: imageFile("view.jpg")),
            msg(.groupSnd, "nice view", -95, quote: quote(.groupRcv(groupMember: bob), "", image: landscape)),
            msg(.groupRcv(groupMember: alice), "Plan for today:\n1. review\n2. **release**", -90),
            msg(.groupRcv(groupMember: bob), "", -80, content: .voice(text: "", duration: 21), file: CIFile.getSample(fileId: id(), fileName: "voice.m4a", fileSize: 30_720, filePath: nil, fileStatus: .rcvInvitation)),
            msg(.groupRcv(groupMember: carol), "", -70, content: .file(""), file: CIFile.getSample(fileId: id(), fileName: "notes.txt", fileSize: 2_048, filePath: nil, fileStatus: .rcvInvitation))
        ], terminal: terminal)
    }

    func overviewChannel(terminal: Bool) -> ChatRows {
        chatRows(newsChat, [
            event(.channelRcv, .rcvGroupEvent(rcvGroupEvent: .groupUpdated(groupProfile: news.groupProfile)), -210),
            msg(.channelRcv, "**Version 7.1** is out", -200, reactions: [reaction(.thumbsup, 12), reaction(.heart, 5, mine: true)]),
            msg(.channelRcv, "## What's new\n- terminal layout\n- faster sync", -190),
            msg(.channelRcv, "Screenshot of the new layout", -180, content: .image(text: "Screenshot of the new layout", image: landscape), file: imageFile("screenshot.jpg"))
        ], terminal: terminal)
    }
}


// MARK: - PopopxLocationPayload

/// Encoding and decoding of the location payload, run against the type the app actually ships.
///
/// **Why this file**: `Tests iOS` is `com.apple.product-type.bundle.ui-testing` (it drives `XCUIApplication`, so it cannot see
/// an internal app type at all), and `POPOPX Snapshots` is the one target in the project that is
/// `com.apple.product-type.bundle.unit-test` with `TEST_HOST`/`BUNDLE_LOADER` pointing at `POPOPX.app` - which is exactly what
/// `@testable import POPOPX` at the top of this file needs. Adding a new test file would mean a `.pbxproj` entry, and that is a
/// red line, so the cases land here, in the file the project already mounts.
///
/// Nothing below touches MapKit, CoreLocation or a view: `wireString` escapes every field through the `.alphanumerics`
/// allowlist, so both directions are pure string arithmetic. Run it with
/// `xcodebuild test -scheme "POPOPX (iOS)" -only-testing:"POPOPX Snapshots/PopopxLocationPayloadTests"`.
final class PopopxLocationPayloadTests: XCTestCase {

    /// The two directions of one payload have to agree, on the wire line and on the whole two-line message.
    private func assertRoundTrip(
        _ payload: PopopxLocationPayload,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertEqual(PopopxLocationPayload.parse(from: payload.wireString),
                       payload as PopopxLocationPayload?,
                       "wire: \(payload.wireString)",
                       file: file, line: line)
        XCTAssertEqual(PopopxLocationPayload.parse(from: payload.messageContent),
                       payload as PopopxLocationPayload?,
                       "message: \(payload.messageContent)",
                       file: file, line: line)
    }

    // MARK: Encoding

    func testEncodeFixedSixDigitsLatitudeFirst() throws {
        XCTAssertEqual(
            PopopxLocationPayload(latitude: 22.543096, longitude: 114.057865).wireString,
            "popopx://loc?lat=22.543096&lon=114.057865"
        )
    }

    func testEncodePadsShorterPrecisionAndKeepsTheSign() throws {
        XCTAssertEqual(
            PopopxLocationPayload(latitude: 22.5, longitude: -114.125, name: "Home").wireString,
            "popopx://loc?lat=22.500000&lon=-114.125000&name=Home"
        )
    }

    func testEncodeFieldOrderIsLatLonNameAddr() throws {
        XCTAssertEqual(
            PopopxLocationPayload(latitude: 1, longitude: 2, name: "n", address: "a").wireString,
            "popopx://loc?lat=1.000000&lon=2.000000&name=n&addr=a"
        )
    }

    func testCoordinateStringAndKeyShareTheWiresSpelling() throws {
        let payload = PopopxLocationPayload(latitude: 22.543096, longitude: 114.057865)
        XCTAssertEqual(payload.coordinateString, "(22.543096, 114.057865)")
        XCTAssertEqual(payload.coordinateKey, "22.543096,114.057865")
        XCTAssertTrue(payload.wireString.contains("lat=22.543096"), payload.wireString)
        XCTAssertTrue(payload.wireString.contains("lon=114.057865"), payload.wireString)
    }

    func testWhitespaceOnlyFieldsBecomeNil() throws {
        let payload = PopopxLocationPayload(latitude: 0, longitude: 0, name: "  \n\t ", address: " x ")
        XCTAssertNil(payload.name)
        XCTAssertEqual(payload.address, "x")
        XCTAssertEqual(payload.wireString, "popopx://loc?lat=0.000000&lon=0.000000&addr=x")
    }

    func testDisplayNameFallsBackToCoordinates() throws {
        XCTAssertEqual(PopopxLocationPayload(latitude: 0, longitude: 0).displayName, "(0.000000, 0.000000)")
        XCTAssertEqual(PopopxLocationPayload(latitude: 0, longitude: 0, name: "Café").displayName, "Café")
    }

    func testMessageContentIsExactlyTwoLines() throws {
        let payload = PopopxLocationPayload(latitude: 22.543096, longitude: 114.057865, name: "Shop")
        let lines = payload.messageContent.split(separator: "\n", omittingEmptySubsequences: false)
        XCTAssertEqual(lines.count, 2)
        XCTAssertEqual(lines.last, Substring(payload.wireString))
        XCTAssertTrue(lines.first!.hasPrefix("📍"))
        XCTAssertTrue(lines.first!.contains("Shop"))
        XCTAssertTrue(lines.first!.contains(payload.coordinateString))
    }

    func testNewlinesInsideAPlaceNameCannotStretchTheMessage() throws {
        let payload = PopopxLocationPayload(latitude: 1, longitude: 2, name: "Home\n  Road", address: "Block\t7\nAnnex")
        XCTAssertEqual(payload.name, "Home Road")
        XCTAssertEqual(payload.address, "Block 7 Annex")
        XCTAssertEqual(payload.messageContent.split(separator: "\n", omittingEmptySubsequences: false).count, 2)
        assertRoundTrip(payload)
    }

    // MARK: Round trip

    func testRoundTripOfFieldValuesThatCouldBreakTheEncoding() throws {
        let cases: [(name: String?, address: String?)] = [
            ("Shenzhen North Railway Station", nil),
            ("深圳北站", "深圳市南山区"),
            ("Tom & Jerry", nil),
            ("Block #7", nil),
            ("a=b", nil),
            ("+7 380", nil),
            ("He said \"here\"", nil),
            ("Home / Work", nil),
            ("%", nil),
            ("a?b", nil),
            ("10% off", "25% Street & 5th Ave"),
            ("🏠", nil),
            ("Café ⌘", nil),
            ("Münchner Straße 14", "Bruder Str. 14, 10797 Berlin"),
            ("popopx://loc?lat=0&lon=0", nil),
            ("📍 marked", nil),
            ("", nil),
            (nil, "Only an address"),
            (nil, nil)
        ]
        for pair in cases {
            assertRoundTrip(PopopxLocationPayload(latitude: 48.858370, longitude: 2.294481,
                                                  name: pair.name, address: pair.address))
        }
    }

    func testRoundTripOfRangeLimits() throws {
        for coordinate in [(90.0, 180.0), (-90.0, -180.0), (0.0, 0.0), (89.999999, -179.999999)] {
            let payload = PopopxLocationPayload(latitude: coordinate.0, longitude: coordinate.1, name: "Edge")
            assertRoundTrip(payload)
        }
    }

    func testSixDigitsIsTheContractsPrecisionSoAFinerInputRounds() throws {
        // `%.6f` rounds 89.9999999 up to 90.000000: still inside the range, still a valid payload.
        let payload = PopopxLocationPayload(latitude: 89.9999999, longitude: -179.9999999)
        XCTAssertEqual(payload.wireString, "popopx://loc?lat=90.000000&lon=-180.000000")
        let decoded = try XCTUnwrap(PopopxLocationPayload.parse(from: payload.wireString))
        XCTAssertEqual(decoded.latitude, 90.0)
        XCTAssertEqual(decoded.longitude, -180.0)
    }

    func testRecognizesThePayloadEmbeddedInASentence() throws {
        let payload = PopopxLocationPayload(latitude: 48.858370, longitude: 2.294481, name: "Tour Eiffel")
        let wire = payload.wireString
        for text in ["\(wire)", "meet me at \(wire) tonight", "note\n\(wire)\nthanks", "  \(wire)   "] {
            XCTAssertEqual(PopopxLocationPayload.parse(from: text), payload as PopopxLocationPayload?, text)
        }
    }

    func testSeveralCandidatesTakeTheLastOne() throws {
        let decoded = try XCTUnwrap(
            PopopxLocationPayload.parse(from: "popopx://loc?lat=1&lon=2 name popopx://loc?lat=3&lon=4")
        )
        XCTAssertEqual(decoded.latitude, 3)
        XCTAssertEqual(decoded.longitude, 4)
    }

    func testTheMachineLineWinsEvenWhenTheReadableLineCarriesACoordinate() throws {
        let payload = PopopxLocationPayload(latitude: 52.52, longitude: 13.405, name: "popopx://loc?lat=0&lon=0")
        let decoded = try XCTUnwrap(PopopxLocationPayload.parse(from: payload.messageContent))
        XCTAssertEqual(decoded.latitude, 52.52, "taking the first candidate would report the coordinates hidden in the place name")
        XCTAssertEqual(decoded.longitude, 13.405)
        XCTAssertEqual(decoded.name, payload.name)
    }

    func testVoucherLineDoesNotHideTheLocationPayload() throws {
        let payload = PopopxLocationPayload(latitude: 52.52, longitude: 13.405, name: "Shop")
        let text = payload.messageContent + "\npopopx://voucher?id=v1&n=2&sig=ab"
        XCTAssertEqual(PopopxLocationPayload.parse(from: text), payload as PopopxLocationPayload?, text)
    }

    // MARK: Rejection

    func testRejectsOutOfRangeCoordinates() throws {
        let queries = ["lat=91&lon=0", "lat=-91&lon=0", "lat=0&lon=181", "lat=0&lon=-181",
                       "lat=90.000001&lon=0", "lat=0&lon=180.000001", "lat=1e9&lon=0", "lat=0&lon=1e9",
                       "lat=+91&lon=0"]
        for query in queries {
            XCTAssertNil(PopopxLocationPayload.parse(from: "popopx://loc?\(query)"), query)
        }
    }

    func testRejectsNonFiniteCoordinates() throws {
        let queries = ["lat=nan&lon=0", "lat=0&lon=nan", "lat=NaN&lon=0", "lat=inf&lon=0", "lat=-inf&lon=0",
                       "lat=0&lon=inf", "lat=infinity&lon=0", "lat=1e999&lon=0", "lat=-1e999&lon=0"]
        for query in queries {
            XCTAssertNil(PopopxLocationPayload.parse(from: "popopx://loc?\(query)"), query)
        }
    }

    func testRejectsMissingOrUnparsableCoordinates() throws {
        let queries = ["lon=0", "lat=0", "lat=0&lon=", "lat=&lon=0", "lat", "lat=abc&lon=0", "lat=0&lon=x",
                       "addr=Somewhere"]
        for query in queries {
            XCTAssertNil(PopopxLocationPayload.parse(from: "popopx://loc?\(query)"), query)
        }
        XCTAssertNil(PopopxLocationPayload.parse(from: "popopx://loc"), "no query at all")
        XCTAssertNil(PopopxLocationPayload.parse(from: "popopx://loc?"), "empty query")
    }

    func testRejectsForeignSchemeAndHost() throws {
        let tokens = ["popox://loc?lat=0&lon=0", "https://loc?lat=0&lon=0", "http://popopx/loc",
                      "popopx://location?lat=0&lon=0", "popopx://locx?lat=0&lon=0", "popopx://loc2?lat=0&lon=0",
                      "popopx:/loc?lat=0&lon=0", "popopx://sec?lat=0&lon=0", "popopx://voucher?lat=0&lon=0"]
        for token in tokens {
            XCTAssertNil(PopopxLocationPayload.parse(from: token), token)
        }
    }

    func testIgnoresPlainAndEmptyText() throws {
        XCTAssertNil(PopopxLocationPayload.parse(from: ""))
        XCTAssertNil(PopopxLocationPayload.parse(from: "   \n\t "))
        XCTAssertNil(PopopxLocationPayload.parse(from: "no location here"))
        XCTAssertNil(PopopxLocationPayload.parse(from: "📍 [Location] Shenzhen (22.543096, 114.057865)"))
    }

    func testStrayKeysAreDroppedAndThePayloadStaysValid() throws {
        let decoded = try XCTUnwrap(
            PopopxLocationPayload.parse(from: "popopx://loc?lat=1&lon=2&sig=abc&token=xyz&name=n")
        )
        XCTAssertEqual(decoded.latitude, 1)
        XCTAssertEqual(decoded.longitude, 2)
        XCTAssertEqual(decoded.name, "n")
        XCTAssertNil(decoded.address)
    }

    func testEncodedKeyNamesCannotBypassTheWhitelist() throws {
        // `na%6De` decodes to `name`, but the whitelist compares the raw encoded bytes, so it never gets in.
        let decoded = try XCTUnwrap(
            PopopxLocationPayload.parse(from: "popopx://loc?lat=1&lon=2&na%6De=bypass")
        )
        XCTAssertNil(decoded.name)
    }

    func testRejectsSyntacticallyLegalButInvalidUtf8Escapes() throws {
        let queries = ["lat=0&lon=0&name=%C0%80", "lat=0&lon=0&name=%FF", "lat=0&lon=0&addr=%C0%80",
                       "lat=0&lon=0&name=abc%FFdef", "lat=0&lon=0&name=%ED%A0%80"]
        for query in queries {
            XCTAssertNil(PopopxLocationPayload.parse(from: "popopx://loc?\(query)"), query)
        }
    }

    func testAMalformedEscapeIsRepairedByUrlComponentsNotFatal() throws {
        // Documented in the header of PopopxLocation.swift: `%zz` comes back as the literal text, so the payload stays valid.
        let decoded = try XCTUnwrap(
            PopopxLocationPayload.parse(from: "popopx://loc?lat=1&lon=2&name=%zz")
        )
        XCTAssertEqual(decoded.name, "%zz")
    }
}

// MARK: - NODE_CMD silent signalling (round 15)

/// Pure tests for the `PopopxNodeCmd` wire format and the `PopopxNodeResultCard`
/// decoder. They run on the simulator with no device, no network, and no running API —
/// the router that suppresses these lines from chat bubbles is exercised separately.
///
/// Ruling 2026-11-21: written now, committed together with the spec/ anchor sweep
/// after the on-device walkthrough passes.
final class PopopxNodeCmdTests: XCTestCase {

    private let service = PopopxNodeServiceId.edgeComputeMesh

    // MARK: - init?(signalPayload:)

    func testSignalPayloadRoundTrip() throws {
        let cmd = PopopxNodeCmd(serviceId: service, action: "status", payload: "{\"ok\":true}")
        let decoded = try XCTUnwrap(PopopxNodeCmd(signalPayload: cmd.signalPayload))
        XCTAssertEqual(decoded.serviceId, service)
        XCTAssertEqual(decoded.action, "status")
        XCTAssertEqual(decoded.payload, "{\"ok\":true}")
    }

    func testWireStringRoundTrip() throws {
        let cmd = PopopxNodeCmd(serviceId: service, action: "result", payload: "{\"n\":7}")
        let decoded = try XCTUnwrap(PopopxNodeCmd(wireString: cmd.wireString))
        XCTAssertEqual(decoded, cmd)
    }

    func testInitRejectsUnknownServiceId() {
        XCTAssertNil(PopopxNodeCmd(signalPayload: "bogus_service::status::{}"))
    }

    func testInitRejectsEmptyAction() {
        XCTAssertNil(PopopxNodeCmd(signalPayload: "\(service.rawValue)::::{}"))
    }

    func testInitRejectsEmptyPayload() {
        XCTAssertNil(PopopxNodeCmd(signalPayload: "\(service.rawValue)::status::"))
    }

    func testInitRejectsTooFewSegments() {
        XCTAssertNil(PopopxNodeCmd(signalPayload: "\(service.rawValue)::status"))
    }

    func testInitRejectsGarbage() {
        XCTAssertNil(PopopxNodeCmd(signalPayload: ""))
        XCTAssertNil(PopopxNodeCmd(signalPayload: "::::"))
        XCTAssertNil(PopopxNodeCmd(wireString: "not a node command"))
        XCTAssertNil(PopopxNodeCmd(wireString: "\(PopopxNodeWire.commandPrefix)garbage"))
    }

    // MARK: - isAccepted

    func testIsAcceptedBoundary() {
        let good = PopopxNodeCmd(serviceId: service, action: "status", payload: "{\"ok\":true}")
        XCTAssertTrue(PopopxNodeWire.isAccepted(good))

        let noAction = PopopxNodeCmd(serviceId: service, action: "", payload: "{}")
        XCTAssertFalse(PopopxNodeWire.isAccepted(noAction))

        let noPayload = PopopxNodeCmd(serviceId: service, action: "status", payload: "")
        XCTAssertFalse(PopopxNodeWire.isAccepted(noPayload))
    }

    // MARK: - decode(command:now:)

    func testDecodeProducesCardWithServiceIdAndAction() {
        let cmd = PopopxNodeCmd(serviceId: service, action: "status", payload: "{\"n\":1}")
        let now = Date(timeIntervalSince1970: 1_700_000_000)
        let card = PopopxNodeResultCard.decode(command: cmd, now: now)

        XCTAssertEqual(card.serviceId, service)
        XCTAssertEqual(card.headline, "status")
        XCTAssertEqual(card.detail, "{\"n\":1}")
        XCTAssertEqual(card.status, .succeeded)
        XCTAssertEqual(card.receivedAtMs, Int64(now.timeIntervalSince1970 * 1_000))
        XCTAssertTrue(card.id.hasPrefix("\(service.rawValue)."))
        XCTAssertNil(card.durationMilliseconds)
    }

    func testDecodeCardIsStableAcrossCalls() {
        let cmd = PopopxNodeCmd(serviceId: service, action: "result", payload: "{\"x\":1}")
        let fixed = Date(timeIntervalSince1970: 1_700_000_000)
        let a = PopopxNodeResultCard.decode(command: cmd, now: fixed)
        let b = PopopxNodeResultCard.decode(command: cmd, now: fixed)
        XCTAssertEqual(a, b, "decode is a pure function of (command, now); any drift means a hidden clock")
    }
}

/// Hand-written wire bodies.
///
/// Nothing in the app encodes this format, on purpose: the signature covers the bytes the generator emitted,
/// and a client that re-serialised a payload before comparing it would be testing its own encoder rather than
/// the contract. So the fixtures below are JSON text, the parser is the thing under test, and the order the
/// keys are emitted in is spelled out wherever a leg depends on it.
private enum Cfg {
    /// The kid of the production anchor, which is the only key `PopopxServerConfigTrust` lists. Deriving it is
    /// `PopopxServerConfigTrust.keyId(forPublicKeyHex:)`'s job; it is written out here so a leg that changes
    /// the anchor fails loudly instead of inheriting whatever the anchor happens to be.
    static let kid = "k-ad1dc5463a"
    static let key = "rWq7g9sYtLpQ4nJ3mKvB2xNcZeA8dF1hUiO6yT0sPbk"
    static let onion = "beccx4yfxxbvyhqypaavemqurytl6hozr47wfc7uuecacjqdvwpw2xid.onion"
    /// Fifty-four base32 characters instead of fifty-six: legal in the host field, whose rule is a suffix test,
    /// and illegal as the alternate address, whose rule is an exact length. Two different grammars for two
    /// different questions, recorded rather than smoothed over.
    static let onionShort = "ad6xhxrkmr26oa4xopzq3l7w2vz5pqupgblxhkyt3dhy3l7qfjgdbd.onion"
    static let iat = 1_760_000_000
    static let now = 1_760_086_400
    static let exp = 1_760_604_800
    /// Standard base64 of twenty zero bytes — what coturn recomputes an HMAC-SHA1 to. Padded, unlike everything
    /// else on this wire, because this value is spelled as the TURN server spells it. The twenty bytes matter:
    /// the validator refuses any other decoded length, so a shorter placeholder reads as a malformed frame.
    static let credential = "AAAAAAAAAAAAAAAAAAAAAAAAAAA="

    /// The test-admitted suffix every build carries: `PopopxServerConfigLimits.publicHostnameSuffixes` lists it
    /// beside the brand domain, the sanitized presets dial it, and a clone or CI resolves it without any local
    /// configuration — this is the allowlist the fixtures are injected with. `PopopxServerConfigTests.setUp`
    /// re-checks the admission once per run, so a fixture can never drift back to a domain nobody admits.
    static let admittedDomain = "example.invalid"
    static func host(_ name: String) -> String { "\(name).\(admittedDomain)" }

    /// A complete frame with a real body and a real signature, made by
    /// `scripts/ios/server-config-mint.swift` against a throwaway seed. The app must refuse it, and refuse it
    /// at the signature; the seed lives nowhere in this repository, so nothing downstream of verification can
    /// be reached from a test. Its own expiry is irrelevant: verification happens first.
    static let forged = "::popopx_sys::SERVER_CFG_V1::POPOPXCFG1-eNpdkMGOgjAURf_lrdGUKZXCzoTIiI5mHBTRmEkVGAsUUVCrxn-fCjt3N-fdexbvARewdQ2q-Ai2qUHGI7Ah65CeYRLGTGKABnGxU_BuqchZrfqmRTDWETHUTZYtsDChL1AJBdZrQOHZv04RCb3gh56ytLDiseek3_vB6DIMIxoZ0qVLfZsP59CsaLfiosxj2eUCNhsNZFK3qojp7BMXU79juTRfmNuAib0snTDydCkCM8Ve6TJnRuZ_0M70d1dRJ41qJMrVZLLki5Unf90P30xnc-EMZLD8wtN-cS7u-Dz2UX3s96FZ4XfTKc7ZTblU5Lu4DeUhB_sBbJepPx2SRE1F1fyVX8HGPYTU7qDAK9S1KveQQRF6Pv8B9UFy5w.xWPSYMMPbnFQvy52_Cvwb5tRiUxUPr7LxjEpM4gk4J7OiAcGFj95hutSCQXc-PLX4F0cp-3tRq9dtjikxDYQDQ"

    /// One body and one stream: the canonical encoder's bytes for a minimal cluster whose only host is the
    /// admitted placeholder above, and the `zlib` level-9 stream over exactly those bytes. This is the pair
    /// the inflater is measured against, so a refusal here is a refusal of the bytes that actually travel and
    /// not of an approximation of them. The pair moved with the fixture host: the retired body (whose host was
    /// the old upstream domain) re-derived bit-for-bit with `zlib.compress(body, 9)`, so this stream is
    /// derived the same way — the bytes change only because the host that is signed did.
    static let canonicalBody =
        #"{"v":1,"seq":7,"kid":"k-ad1dc5463a","enc":"z9","iat":1760000000,"exp":1760604800,"smp":[["rWq7g9sYtLpQ4nJ3mKvB2xNcZeA8dF1hUiO6yT0sPbk","smp8.example.invalid"]],"xftp":[],"ntf":[],"relay":[],"ice":[],"pol":{"ack":"on","ms":1,"iw":3600,"ro":100,"ttl":604800}}"#
    static let canonicalDeflate =
        "eNolj8sOgjAQRf9l1mhAsGB3unChxkeiMWpY1FK0AQrSBqvGf3ewszo588idD3RAAw+0eACNPShkBhSKAcuCjI8j"
        + "EjLwQCiO8j1BlMzgfEx8V9izjRPEj5Je6ArF5QLt8RHfJvpkVs0uUouwWnazkV3zs5gm2Ty4H+SGvPa+3l4L+G8l"
        + "Q2FZ1ZRiKFXHSgySph7Y3PT3kJTJHbSiZC+HkgsHTV0C/QDjBSatFV6s9P8x+QQakj5YW6PowRicdXG/3x/kKUn3"
    /// `sha256(canonicalBody)` in hex, first sixteen characters: the known answer behind `bodyHash(of:)`.
    static let canonicalHash = "160583d762365607"

    /// One `[key, host]` pair, without the brackets.
    static func pair(_ host: String, key: String = Cfg.key) -> String { "\"\(key)\",\"\(host)\"" }

    /// `[[key, host], …]`.
    static func roster(_ hosts: [String], key: String = Cfg.key) -> String {
        "[" + hosts.map { "[\(pair($0, key: key))]" }.joined(separator: ",") + "]"
    }

    /// `[{…}, …]` for the `ice` roster, which is the only list of objects on this wire.
    static func ice(_ entries: String...) -> String { "[" + entries.joined(separator: ",") + "]" }

    /// `smp1.example.invalid`, `smp2.example.invalid`, … — the spelling the roster caps are measured against.
    static func names(_ count: Int, prefix: String = "smp") -> [String] {
        (1...count).map { host("\(prefix)\($0)") }
    }

    /// The five policy keys, which the generator emits whether or not the operator set them. An override of a
    /// key that is not one of the five is appended rather than dropped, because the parser's alias tolerance
    /// (`install_window`) and its refusal of keys the generator never emits (`rollout`) are both measured
    /// against bodies that actually carry those keys.
    static func policy(_ overrides: (String, String?)...) -> String {
        var fields = [("ack", #""on""#), ("ms", "1"), ("iw", "3600"), ("ro", "100"), ("ttl", "604800")]
        for (name, value) in overrides {
            if let index = fields.firstIndex(where: { $0.0 == name }) {
                if let value { fields[index].1 = value } else { fields.remove(at: index) }
            } else if let value {
                fields.append((name, value))
            }
        }
        return "{" + fields.map { "\"\($0.0)\":\($0.1)" }.joined(separator: ",") + "}"
    }

    /// The twelve wire keys, in the order the generator emits them.
    static func body(_ overrides: (String, String?)...) -> String { compose(overrides, reversed: false) }

    /// The same body with the emission order reversed: key order is the signed form, so a decoder that read the
    /// object rather than depended on where each key sat must answer identically.
    static func reversedBody(_ overrides: (String, String?)...) -> String { compose(overrides, reversed: true) }

    private static func compose(_ overrides: [(String, String?)], reversed: Bool) -> String {
        var fields: [(String, String)] = [
            ("v", "1"),
            ("seq", "7"),
            ("kid", "\"\(kid)\""),
            ("enc", #""z9""#),
            ("iat", "\(iat)"),
            ("exp", "\(exp)"),
            ("smp", roster([host("smp8")])),
            ("xftp", roster([host("xftp1")])),
            ("ntf", roster([host("ntf3")])),
            ("relay", "[]"),
            ("ice", "[]"),
            ("pol", policy()),
        ]
        for (name, value) in overrides {
            if let index = fields.firstIndex(where: { $0.0 == name }) {
                if let value { fields[index].1 = value } else { fields.remove(at: index) }
            } else if let value {
                fields.append((name, value))
            }
        }
        if reversed { fields.reverse() }
        return "{" + fields.map { "\"\($0.0)\":\($0.1)" }.joined(separator: ",") + "}"
    }
}

// The signed server-cluster update: the wire grammar, the body rules, the inflate ceiling, the receipt, the
// merge and the decision arithmetic. Every test here needs no key, no network, no database and no view.
//
// What is deliberately NOT tested: that a frame signed by the production key is accepted. The private half of
// that key never enters this repository, so a passing case would have to smuggle a signing key into the test
// target, and an anchor that doubles as a way to mint frames is not an anchor. Every frame leg below therefore
// fails closed at the signature, which is the half worth proving in a suite: a line nobody signed must change
// nothing. The positive leg is minted out of repository by `scripts/ios/server-config-mint.swift`, classified
// there by the signing service's own validator, and walked on a device.
@MainActor
final class PopopxServerConfigTests: XCTestCase {
    /// Spellings the probe matcher dials; the shape is what matters there, not the value.
    private let keyHash = String(repeating: "A", count: 43)
    private let cluster = "smp1.popopx.chat"

    /// The fixtures are injected with the allowlist every build compiles in
    /// (`PopopxServerConfigLimits.publicHostnameSuffixes`) rather than with the host bundle's configured
    /// suffixes: a clone or CI admits the sanitized placeholder because the presets dial it. Checking it here
    /// once keeps a future allowlist edit from resurfacing as nineteen unexplained `entryHostUnadmitted`
    /// refusals, where the actual cause would be one line away from every failure.
    override func setUp() {
        super.setUp()
        XCTAssertTrue(
            PopopxServerConfigHost.isAdmitted(Cfg.host("smp1")),
            "the fixture domain \(Cfg.admittedDomain) is not admitted by \(PopopxServerConfigLimits.admittedHostnameSuffixes)"
        )
    }

    private func parse(_ body: String) -> Result<PopopxServerConfigFrame, PopopxServerConfigRejection> {
        PopopxServerConfigBodyParser.parse(body: Data(body.utf8), now: Cfg.now, keyIndex: 0)
    }

    /// A body the fixtures call legal, or a failure naming the reason it was not. Reading a field off a body
    /// that was actually refused would pass on the wrong evidence, so acceptance is asserted here once.
    private func frame(_ body: String, file: StaticString = #filePath, line: UInt = #line) throws -> PopopxServerConfigFrame {
        switch parse(body) {
        case let .success(value):
            return value
        case let .failure(reason):
            return try XCTUnwrap(
                nil as PopopxServerConfigFrame?,
                "expected this body to be accepted, got \(reason.rawValue): \(body)",
                file: file, line: line
            )
        }
    }

    private func refused(_ body: String, _ expected: PopopxServerConfigRejection, _ message: String = "",
                         file: StaticString = #filePath, line: UInt = #line) {
        let context = message.isEmpty ? "" : " (\(message))"
        switch parse(body) {
        case let .failure(reason):
            XCTAssertEqual(reason, expected, "refused for \"\(reason.rawValue)\" instead of \(expected.rawValue): \(body)\(context)",
                           file: file, line: line)
        case .success:
            XCTFail("the body was accepted: \(body)\(context)", file: file, line: line)
        }
    }

    /// The refusal a whole line earns, which is a different question from the refusal a body earns: the frame
    /// path verifies and inflates before it ever reaches the parser.
    private func refusedLine(_ text: String, _ expected: PopopxServerConfigRejection, _ message: String = "",
                             file: StaticString = #filePath, line: UInt = #line) {
        let context = message.isEmpty ? "" : " (\(message))"
        switch PopopxServerConfigWire.decodeConfigFrame(text, now: Cfg.now) {
        case let .failure(reason):
            XCTAssertEqual(reason, expected, "refused for \"\(reason.rawValue)\" instead of \(expected.rawValue)\(context)",
                           file: file, line: line)
        case .success:
            XCTFail("the line was accepted: \(text)\(context)", file: file, line: line)
        }
    }

    // MARK: - Fail closed

    func testAForgedFrameIsRefusedAtTheSignatureAndNowhereLater() {
        // The order is the point. This frame carries a body that satisfies every other rule in this file, a
        // correct signature over the right preimage, and a key this device does not trust; were it refused as
        // `.expired` or `.keyIdMismatch` the test would be proving the validator rather than the verifier.
        refusedLine(Cfg.forged, .signatureNotVerifying)
    }

    func testTheCompressedSegmentIsNeverTouchedBeforeTheSignature() {
        // 382 characters that are not a deflate stream, with a 86-character signature nobody made. If anything
        // downstream of verification could refuse a frame, this leg would come back with a deflate or a JSON
        // reason — which is how an error channel becomes an oracle for probing the parser.
        let line = PopopxServerConfigWire.configPrefix + PopopxServerConfigLimits.tokenPrefix
            + String(repeating: "A", count: 382) + "." + String(repeating: "A", count: 86)
        refusedLine(line, .signatureNotVerifying)
    }

    func testNeitherHalfOfAFrameCanBepickedUpAfterTheOtherIsAltered() {
        // Changing one character of either segment must change the answer, and the answer is a refusal: the
        // signature covers the compressed segment as text, so a payload edited in transit is detected without
        // the device ever reading it.
        let parts = Cfg.forged.split(separator: ".", omittingEmptySubsequences: false)
        XCTAssertEqual(parts.count, 2, "one dot separates the two segments")
        for index in parts.indices {
            var pieces = parts
            pieces[index] = Substring(String(pieces[index].dropFirst()) + "A")
            let tampered = pieces.joined(separator: ".")
            if tampered == Cfg.forged { continue }
            if case .success = PopopxServerConfigWire.decodeConfigFrame(tampered, now: Cfg.now) {
                XCTFail("segment \(index) was altered and the frame still decoded")
            }
        }
    }

    // MARK: - Wire grammar, before anything is decoded

    func testTheTokenIsRefusedBeforeItsHalvesAreDecoded() {
        let sig = String(repeating: "A", count: PopopxServerConfigLimits.signatureSegmentCharacters)
        let token = PopopxServerConfigWire.configPrefix
        for (label, line, expected) in [
            ("a kind this module does not own", "::popopx_sys::SERVER_CFG_V2::POPOPXCFG1-AAAA.\(sig)", PopopxServerConfigRejection.framePrefixMissing),
            ("a future token tag", token + "POPOPXCFG2-AAAA.\(sig)", .tokenMalformed),
            ("no signature segment", token + "POPOPXCFG1-AAAA", .tokenMalformed),
            ("a third segment", token + "POPOPXCFG1-AAAA.\(sig).BBBB", .tokenMalformed),
            ("an empty compressed segment", token + "POPOPXCFG1-.\(sig)", .tokenMalformed),
            // Padding is outside the alphabet, so it is a structural error rather than a decoding one: the
            // generator emits unpadded base64url and `=` cannot appear anywhere on this wire.
            ("a padded compressed segment", token + "POPOPXCFG1-AAAA=.\(sig)", .tokenMalformed),
            ("a signature one character short", token + "POPOPXCFG1-AAAA.\(sig.dropLast())", .signatureSegmentMalformed),
            ("a signature one character long", token + "POPOPXCFG1-AAAA.\(sig)A", .signatureSegmentMalformed),
        ] {
            refusedLine(line, expected, "the frame with \(label)")
        }
    }

    func testTheSegmentCeilingIsCountedInScalarsNotGraphemes() {
        let ceiling = PopopxServerConfigLimits.maximumSegmentCharacters
        XCTAssertEqual(ceiling, 1_024)
        // Python's `len` counts code points; Swift's `String.count` counts grapheme clusters. The two only
        // diverge off ASCII, and a guard written in clusters would accept a segment the signing side calls too
        // long. These two lines differ by exactly one scalar and one cluster, so which unit the guard uses is
        // the only thing that can decide between them.
        let accent = "e\u{0301}"
        XCTAssertEqual(accent.unicodeScalars.count, 2)
        XCTAssertEqual(accent.count, 1)
        func segment(withScalars scalars: Int) -> String {
            PopopxServerConfigWire.configPrefix + PopopxServerConfigLimits.tokenPrefix
                + String(repeating: "A", count: scalars - PopopxServerConfigLimits.tokenPrefix.unicodeScalars.count - 2)
                + accent
        }
        let at = segment(withScalars: ceiling)
        XCTAssertEqual(at.unicodeScalars.count - PopopxServerConfigWire.configPrefix.unicodeScalars.count, ceiling)
        XCTAssertNotEqual(refusalReason(at), .segmentTooLong, "at the ceiling the length guard is not what stops it")
        XCTAssertEqual(refusalReason(segment(withScalars: ceiling + 1)), .segmentTooLong, "one scalar over is refused on length")
        // The character count this ceiling replaces was a line-length budget shared with the commerce codec;
        // an over-long frame must still be hidden by the shape gate, or it renders as a bubble.
        XCTAssertTrue(PopopxServerConfigWire.isControlText(segment(withScalars: ceiling + 1)))
    }

    private func refusalReason(_ text: String) -> PopopxServerConfigRejection? {
        if case let .failure(reason) = PopopxServerConfigWire.decodeConfigFrame(text, now: Cfg.now) { return reason }
        return nil
    }

    // MARK: - Shape gate, independent of verification

    func testTheGateJudgesShapeAndNotContent() {
        XCTAssertTrue(PopopxServerConfigWire.isControlText("::popopx_sys::SERVER_CFG_V1::nonsense!"))
        XCTAssertTrue(PopopxServerConfigWire.isControlText("::popopx_sys::SERVER_CFG_ACK::"))
        XCTAssertFalse(PopopxServerConfigWire.isControlText("::popopx_sys::SERVER_CFG_V2::eyJ2IjoxfQ"))
        XCTAssertFalse(PopopxServerConfigWire.isControlText("::popopx_sys:: SERVER_CFG_V1::x"), "a space splits the kind off")
        XCTAssertFalse(PopopxServerConfigWire.isControlText("please set my servers"))
        // A frame too long for the ceiling is still hidden, and a frame whose body is not even base64 is still
        // hidden: this gate exists so that a line in our grammar is never a message, whatever it contains.
        XCTAssertTrue(PopopxServerConfigWire.isControlText("::popopx_sys::SERVER_CFG_V1::" + String(repeating: "A", count: 4_000)))
        XCTAssertTrue(PopopxServerConfigWire.isControlText(Cfg.forged))
    }

    func testTheTwoKindsRemainDistinctFromEachOther() {
        XCTAssertEqual(PopopxServerConfigWire.configPrefix, "::popopx_sys::SERVER_CFG_V1::")
        XCTAssertEqual(PopopxServerConfigWire.ackPrefix, "::popopx_sys::SERVER_CFG_ACK::")
        XCTAssertFalse(PopopxServerConfigWire.configPrefix.hasPrefix(PopopxServerConfigWire.ackPrefix))
        XCTAssertFalse(PopopxServerConfigWire.ackPrefix.hasPrefix(PopopxServerConfigWire.configPrefix))
        // The gate is an alternation over both kinds. If one ever became a prefix of the other, a receipt
        // travelling back through this device's own receive path would be read as a configuration frame.
        XCTAssertTrue(PopopxServerConfigWire.isControlText(PopopxServerConfigWire.ackFrame(seq: 7, bodyHash: nil)!))
    }

    // MARK: - Body rules

    func testTheSameValuesArriveWhicheverOrderTheKeysAreEmittedIn() throws {
        // Key order is the signed form and the generator never sorts, so the decoder must read the object. Two
        // bodies that say the same thing in opposite orders must produce the same model — while their hashes
        // differ, which is the reason nothing here is ever re-serialised before it is compared.
        let forward = try frame(Cfg.body())
        let backward = try frame(Cfg.reversedBody())
        XCTAssertEqual(backward.payload, forward.payload, "the values do not depend on emission order")
        XCTAssertNotEqual(backward.bodyHash, forward.bodyHash, "the bytes do: the hash is over what was signed")
        XCTAssertEqual(forward.body, Data(Cfg.body().utf8), "the frame carries the body it was made from")
        XCTAssertEqual(forward.trustedKeyIndex, 0)
    }

    func testTheIdentityBlockFollowsTheGeneratorsGrammar() throws {
        refused(Cfg.body(("v", "2")), .formatVersionUnsupported, "a second format version is not this one")
        refused(Cfg.body(("v", "true")), .formatVersionUnsupported, "a boolean is not a version")
        refused(Cfg.body(("v", nil)), .formatVersionUnsupported)
        refused(Cfg.body(("enc", "\"z8\"")), .encodingUnknown)
        refused(Cfg.body(("enc", nil)), .encodingUnknown)
        // `kid` is checked for shape before it is checked for trust, and the two reasons are different bugs: a
        // malformed id is a hand-edited body, a well-formed wrong id is a frame signed by one key and claiming
        // another.
        refused(Cfg.body(("kid", "\"k-ZZZ\"")), .keyIdMalformed)
        refused(Cfg.body(("kid", "\"k-ad1dc5463a!\"")), .keyIdMalformed)
        refused(Cfg.body(("kid", "\"k-AD1DC5463A\"")), .keyIdMalformed, "the id is lowercase hex")
        refused(Cfg.body(("kid", "7")), .keyIdMalformed)
        refused(Cfg.body(("kid", "\"k-0000000000\"")), .keyIdMismatch, "a well-formed id for a key that did not sign this")
        XCTAssertEqual(try frame(Cfg.body()).payload.keyId, Cfg.kid)
    }

    func testCountersAreIntegersInsideTheCeiling() throws {
        refused(Cfg.body(("seq", nil)), .sequenceMissing)
        refused(Cfg.body(("seq", "0")), .sequenceMissing, "generation zero is the absence of a generation")
        refused(Cfg.body(("seq", "true")), .sequenceMissing, "JSONSerialization bridges true to an NSNumber")
        refused(Cfg.body(("seq", "1.5")), .sequenceMissing)
        refused(Cfg.body(("seq", "1e3")), .sequenceMissing, "an exponent is a different claim, not 1000 spelled oddly")
        refused(Cfg.body(("seq", "-1")), .sequenceMissing)
        refused(Cfg.body(("seq", "\"7\"")), .sequenceMissing)
        // The ceiling is a counter ceiling, so the leg that matters is the value one above it: as a double,
        // 2^53 and 2^53+1 are the same number, and a comparison in floating point lets the larger one through.
        refused(Cfg.body(("seq", "9007199254740993")), .sequenceMissing, "2^53 plus one is not representable as a counter")
        let top = try frame(Cfg.body(("seq", "9007199254740992")))
        XCTAssertEqual(top.payload.seq, PopopxServerConfigLimits.maximumCounterValue, "the ceiling itself is reachable")
        refused(Cfg.body(("iat", nil)), .issuedAtMissing)
        refused(Cfg.body(("exp", nil)), .expiryMissing)
        refused(Cfg.body(("iat", "\(Cfg.exp)")), .expiryNotAfterIssue)
        refused(Cfg.body(("iat", "\(Cfg.exp + 1)"), ("exp", "\(Cfg.exp)")), .expiryNotAfterIssue)
        refused(Cfg.body(("exp", "\(Cfg.iat + 31 * 86_400)")), .validitySpanTooLong)
        XCTAssertEqual(try frame(Cfg.body(("exp", "\(Cfg.iat + 30 * 86_400)"))).payload.expiresAt,
                       Cfg.iat + 30 * 86_400, "thirty days is the ceiling, not a refusal")
        refused(Cfg.body(("exp", "\(Cfg.now)")), .expired, "a frame is dead the second it says it is")
        refused(Cfg.body(("exp", "\(Cfg.now - 1)")), .expired)
    }

    func testRostersAreCappedAndTheFirstOneIsNeverEmpty() throws {
        refused(Cfg.body(("smp", nil)), .smpRosterInvalid, "an absent SMP roster would mean remove every server this device dials")
        refused(Cfg.body(("smp", "[]")), .smpRosterInvalid)
        refused(Cfg.body(("smp", #"{"key":"v","host":"smp8.example.invalid"}"#)), .smpRosterInvalid, "the roster itself is the array")
        refused(Cfg.body(("smp", #"[{"key":"\#(Cfg.key)","host":"smp8.example.invalid"}]"#)), .entryShapeInvalid,
                "one entry written as an object is that entry's error, not the list's")
        for count in 1...10 {
            XCTAssertEqual(try frame(Cfg.body(("smp", Cfg.roster(Cfg.names(count))))).payload.smpServers.count, count)
        }
        refused(Cfg.body(("smp", Cfg.roster(Cfg.names(11)))), .smpRosterTooLarge)
        let xftp = Cfg.names(5, prefix: "xftp")
        XCTAssertEqual(try frame(Cfg.body(("xftp", Cfg.roster(Array(xftp.dropLast()))))).payload.xftpServers.count, 4)
        refused(Cfg.body(("xftp", Cfg.roster(xftp))), .xftpRosterTooLarge)
        let ntf = Cfg.names(5, prefix: "ntf")
        XCTAssertEqual(try frame(Cfg.body(("ntf", Cfg.roster(Array(ntf.dropLast()))))).payload.notificationServers.count, 4)
        refused(Cfg.body(("ntf", Cfg.roster(ntf))), .ntfRosterTooLarge)
        // An absent roster is an empty one for the four lists the generator may legitimately have nothing for.
        let empty = try frame(Cfg.body(("xftp", nil), ("ntf", nil), ("relay", nil), ("ice", nil)))
        XCTAssertEqual(empty.payload.xftpServers.count, 0)
        XCTAssertEqual(empty.payload.relays.count, 0)
        XCTAssertEqual(empty.payload.iceServers.count, 0)
        let relay = #"["relay.example.invalid","\#(Cfg.key)"]"#
        XCTAssertEqual(try frame(Cfg.body(("relay", "[\(relay),\(relay)]"))).payload.relays.count, 2)
        refused(Cfg.body(("relay", "[\(relay),\(relay),\(relay)]")), .relayRosterTooLarge)
        let ice = #"{"t":"stun","h":"stun.example.invalid","p":3478}"#
        XCTAssertEqual(try frame(Cfg.body(("ice", "[\(ice),\(ice),\(ice)]"))).payload.iceServers.count, 3)
        refused(Cfg.body(("ice", "[\(ice),\(ice),\(ice),\(ice)]")), .iceRosterTooLarge)
        refused(Cfg.body(("ice", #""stun:example.invalid""#)), .iceRosterInvalid)
    }

    func testServerEntriesAreTwoOrThreeStringsAndNothingElse() throws {
        refused(Cfg.body(("smp", #"[["\#(Cfg.key)"]]"#)), .entryShapeInvalid, "one field is a fingerprint with nowhere to dial")
        refused(Cfg.body(("smp", #"[["\#(Cfg.key)","smp8.example.invalid","a.onion","extra"]]"#)), .entryShapeInvalid)
        // A number where a string belongs is the entry's own shape error, which is what the generator reports:
        // the list is fine and one value inside it is not.
        refused(Cfg.body(("smp", #"[[7,"smp8.example.invalid"]]"#)), .entryShapeInvalid)
        refused(Cfg.body(("smp", Cfg.roster(["smp8.example.invalid"], key: String(Cfg.key.dropLast())))), .entryKeyInvalid)
        refused(Cfg.body(("smp", Cfg.roster(["smp8.example.invalid"], key: Cfg.key + "=="))), .entryKeyInvalid)
        refused(Cfg.body(("smp", Cfg.roster(["smp8.example.invalid"], key: String(Cfg.key.dropLast()) + "+"))), .entryKeyInvalid,
                "a padded-or-url-safe spelling of `+` is not in this alphabet")
        // One trailing `=` is legal to receive because the generator strips it before signing; keeping it would
        // make the device dial a string that is not the one that was authorized.
        let padded = try frame(Cfg.body(("smp", Cfg.roster(["smp8.example.invalid"], key: Cfg.key + "="))))
        XCTAssertEqual(padded.payload.smpServers.first?.key, Cfg.key, "normalized to the forty-three that were signed")
        XCTAssertEqual(padded.payload.smpServers.first?.key.count, 43)
        let withAlt = try frame(Cfg.body(("smp", #"[["\#(Cfg.key)","smp8.example.invalid","\#(Cfg.onion)"]]"#)))
        XCTAssertEqual(withAlt.payload.smpServers.first?.onion, Cfg.onion)
        XCTAssertEqual(withAlt.payload.smpServers.first?.key.count, 43)
        refused(Cfg.body(("smp", #"[["\#(Cfg.key)","smp8.example.invalid","not-an-onion"]]"#)), .entryOnionInvalid)
        refused(Cfg.body(("smp", #"[["\#(Cfg.key)","smp8.example.invalid","\#(Cfg.onionShort)"]]"#)), .entryOnionInvalid)
    }

    func testAHostIsRefusedByGrammarFirstAndByAdmissionSecond() throws {
        for host in ["smp8.example.invalid", "smp1.popopx.chat", "x1.example.invalid", Cfg.onion, "a.b.example.invalid", "smp-1.example.invalid"] {
            _ = try frame(Cfg.body(("smp", Cfg.roster([host]))))
        }
        let grammar: [(String, String)] = [
            ("SMP8.example.invalid", "uppercase"),
            ("smp_8.example.invalid", "an underscore"),
            ("localhost", "one label"),
            (".example.invalid", "a leading dot"),
            ("smp8.example.invalid.", "a trailing dot"),
            ("-smp8.example.invalid", "a leading hyphen"),
            ("smp8.example.invalid:", "a colon with nothing after it"),
            ("smp8.example.invalid:5223", "a port the cluster does not serve"),
            ("https://smp8.example.invalid", "a scheme"),
            ("smp8.example.invalid?ip=1.2.3.4", "a query"),
            ("", "nothing at all"),
            (String(repeating: "a", count: 244) + ".example.invalid", "over 253 characters"),
        ]
        for (host, label) in grammar {
            refused(Cfg.body(("smp", Cfg.roster([host]))), .entryHostInvalid, label)
        }
        let outside: [(String, String)] = [
            ("smp1.example.com", "a domain nobody here operates"),
            ("evilexample.invalid", "a name that ends like ours without being ours"),
            ("example.invalid.evil.example", "a name that starts like ours"),
            ("smp8.example.invalidx", "a suffix match that is not a suffix"),
        ]
        for (host, label) in outside {
            refused(Cfg.body(("smp", Cfg.roster([host]))), .entryHostUnadmitted, label)
        }
    }

    func testAShortOnionIsALegalHostAndAnIllegalAlternateAddress() throws {
        // Two regexes for two different questions. The host field is admitted by suffix, so a name that is not
        // fifty-six characters long still parses — and this is recorded rather than smoothed over, because the
        // client dials the alternate address only when the name fails, and a wrong address there is a silent
        // failure to connect rather than a wrong-looking name.
        _ = try frame(Cfg.body(("smp", Cfg.roster([Cfg.onionShort]))))
        refused(Cfg.body(("smp", #"[["\#(Cfg.key)","smp8.example.invalid","\#(Cfg.onionShort)"]]"#)), .entryOnionInvalid)
        refused(Cfg.body(("smp", Cfg.roster([Cfg.onion.uppercased()]))), .entryHostInvalid)
    }

    func testRelayEntriesAreHostThenKeyAndNeverPadded() throws {
        let relay = try frame(Cfg.body(("relay", #"[["relay.example.invalid","\#(Cfg.key)"]]"#)))
        XCTAssertEqual(relay.payload.relays.first?.host, "relay.example.invalid")
        XCTAssertEqual(relay.payload.relays.first?.key.count, 43)
        refused(Cfg.body(("relay", #"[["relay.example.invalid","\#(Cfg.key)="]]"#)), .relayKeyInvalid,
                "a relay key is exactly forty-three: the generator never carries it padded")
        refused(Cfg.body(("relay", #"[["relay.example.invalid"]]"#)), .relayEntryShapeInvalid)
        refused(Cfg.body(("relay", #"[["relay.example.invalid","\#(Cfg.key)","extra"]]"#)), .relayEntryShapeInvalid)
        refused(Cfg.body(("relay", #"[["relay.example.com","\#(Cfg.key)"]]"#)), .entryHostUnadmitted,
                "the host rules run here too")
        refused(Cfg.body(("relay", #"[{"h":"relay.example.invalid","k":"\#(Cfg.key)"}]"#)), .relayEntryShapeInvalid)
    }

    // MARK: - The anchor, the hash and the receipt

    func testTheAnchorIsTheProductionKeyAndItsKeyIdIsDerivedNotCarried() throws {
        XCTAssertEqual(PopopxServerConfigTrust.signingPublicKeyHexes.count, 1,
                       "one anchor, until a rotation ships beside the key it retires")
        let hex = try XCTUnwrap(PopopxServerConfigTrust.signingPublicKeyHexes.first)
        XCTAssertEqual(hex.count, PopopxServerConfigLimits.signingKeyCharacters)
        XCTAssertEqual(PopopxServerConfigTrust.keyId(forPublicKeyHex: hex), Cfg.kid)
        XCTAssertNotEqual(PopopxServerConfigTrust.keyId(forPublicKeyHex: String(repeating: "0", count: 64)), Cfg.kid,
                          "an id is a fact about a key, so no body can choose it")
        XCTAssertNil(PopopxServerConfigTrust.keyId(forPublicKeyHex: "not a key"))
        XCTAssertEqual(String(decoding: PopopxServerConfigTrust.signatureDomain, as: UTF8.self),
                       "popopx|popx_srv_cfg_v1|")
    }

    func testTheBodyHashIsTheGeneratorsSixteenHexPrefix() {
        XCTAssertEqual(PopopxServerConfigWire.bodyHash(of: Data(Cfg.canonicalBody.utf8)), Cfg.canonicalHash)
        XCTAssertEqual(PopopxServerConfigWire.bodyHash(of: Data()), "e3b0c44298fc1c14",
                       "SHA-256 of nothing, which is what an empty body hashes to")
        XCTAssertEqual(PopopxServerConfigWire.bodyHash(of: Data("popopx".utf8)).count, 16)
        XCTAssertNotEqual(PopopxServerConfigWire.bodyHash(of: Data(Cfg.reversedBody().utf8)), Cfg.canonicalHash,
                          "the hash is over bytes, so a re-ordered body is a different body")
    }

    func testTheReceiptNamesTheGenerationAndOptionallyTheBody() {
        let hash = PopopxServerConfigWire.bodyHash(of: Data(Cfg.canonicalBody.utf8))
        XCTAssertEqual(PopopxServerConfigWire.ackFrame(seq: 7, bodyHash: hash),
                       "::popopx_sys::SERVER_CFG_ACK::7::" + hash)
        XCTAssertEqual(PopopxServerConfigWire.ackFrame(seq: 7, bodyHash: nil), "::popopx_sys::SERVER_CFG_ACK::7",
                       "a generation the device declined to install is acknowledged without claiming its bytes")
        XCTAssertNil(PopopxServerConfigWire.ackFrame(seq: 0, bodyHash: hash), "there is no generation zero")
        XCTAssertNil(PopopxServerConfigWire.ackFrame(seq: 9_007_199_254_740_993, bodyHash: nil))
        for spelling in ["", "abc", hash.uppercased(), String(hash.dropLast()), hash + "0", String(repeating: "g", count: 16)] {
            XCTAssertNil(PopopxServerConfigWire.ackFrame(seq: 7, bodyHash: spelling), "not a body hash: \(spelling)")
        }
        XCTAssertTrue(PopopxServerConfigWire.isControlText(PopopxServerConfigWire.ackFrame(seq: 7, bodyHash: hash)!),
                      "a receipt travelling back through this device is hidden too")
    }

    // MARK: - Inflate

    func testTheGeneratorsStreamInflatesToTheGeneratorsBytes() throws {
        let data = try XCTUnwrap(Data(base64Encoded: Cfg.canonicalDeflate))
        switch PopopxServerConfigInflator.inflate(data) {
        case let .success(body):
            XCTAssertEqual(body, Data(Cfg.canonicalBody.utf8))
            let parsed = try frame(String(decoding: body, as: UTF8.self))
            XCTAssertEqual(parsed.payload.seq, 7)
            XCTAssertEqual(parsed.payload.smpServers.first?.host, "smp8.example.invalid")
            XCTAssertEqual(parsed.bodyHash, Cfg.canonicalHash)
        case let .failure(reason):
            XCTFail("the service's own stream was refused: \(reason.rawValue)")
        }
    }

    func testNoInflatePathHandsBackPartOfABody() throws {
        let stream = try XCTUnwrap(Data(base64Encoded: Cfg.canonicalDeflate))
        func refusal(for bytes: Data, file: StaticString = #filePath, line: UInt = #line) -> PopopxServerConfigRejection? {
            switch PopopxServerConfigInflator.inflate(bytes) {
            case let .success(body):
                XCTFail("accepted \(body.count) bytes that were not offered whole", file: file, line: line)
                return nil
            case let .failure(reason):
                return reason
            }
        }
        // Cut three bytes short, the way a truncated message arrives. Which refusal a cut produces depends on
        // where the cut lands, so the contract under test is "never partial output" rather than one string.
        XCTAssertEqual(refusal(for: stream.dropLast(3)), .deflateTruncated)
        // A flipped byte in the trailer is the case the checksum exists for: the stream ends where it should,
        // the output is the right length, and only the Adler-32 says the bytes are not the ones that were signed.
        var flipped = stream
        flipped[flipped.count - 1] ^= 0xFF
        XCTAssertEqual(refusal(for: flipped), .checksumMismatch)
        // FDICT set means four extra header bytes naming a preset dictionary the generator never uses; a wrong
        // CM nibble means the bytes are not deflate at all. Both are refused before a decoder is handed them.
        var dictionary = stream
        dictionary[1] |= 0x20
        XCTAssertEqual(refusal(for: dictionary), .deflateHeaderInvalid)
        var method = stream
        method[0] |= 0x01
        XCTAssertEqual(refusal(for: method), .deflateHeaderInvalid)
        XCTAssertEqual(refusal(for: Data()), .deflateHeaderInvalid)
        XCTAssertEqual(refusal(for: Data([0x78, 0xDA])), .deflateHeaderInvalid, "a header and nothing else")
        // 200 010 bytes of padding from 231 bytes of stream, refused whole rather than cut to what fits.
        let bomb = "eNrtwTERACAMBDAvL6MbUrhDADtX79XAnuTl7pPKAg"
            + String(repeating: "A", count: 256) + "C+pQc3aWvK"
        XCTAssertEqual(refusal(for: try XCTUnwrap(Data(base64Encoded: bomb))), .deflateOverCap)
        // The controls, because a decoder that always refuses would pass every assertion above: one byte in,
        // one byte out, and the generator's own stream accepted end to end.
        switch PopopxServerConfigInflator.inflate(try XCTUnwrap(Data(base64Encoded: "eNqrAAAAeQB5"))) {
        case let .success(body): XCTAssertEqual(body, Data("x".utf8))
        case let .failure(reason): XCTFail("a one-byte stream is a real stream: \(reason.rawValue)")
        }
        if case let .failure(reason) = PopopxServerConfigInflator.inflate(stream) {
            XCTFail("the control stream was refused: \(reason.rawValue)")
        }
    }

    // MARK: - ICE, the list a call path would otherwise guess at

    /// A legal TURN entry with one field changed, so that each leg below says exactly which claim it tests.
    private func iceEntry(_ overrides: (String, String?)...) -> String {
        var fields: [(String, String)] = [
            ("t", "\"turn\""),
            ("h", "\"turn.example.invalid\""),
            ("p", "3478"),
            ("u", "\"\(Cfg.iat):abcd\""),
            ("c", "\"\(Cfg.credential)\""),
        ]
        for (name, value) in overrides {
            if let index = fields.firstIndex(where: { $0.0 == name }) {
                if let value { fields[index].1 = value } else { fields.remove(at: index) }
            } else if let value {
                fields.append((name, value))
            }
        }
        return "{" + fields.map { "\"\($0.0)\":\($0.1)" }.joined(separator: ",") + "}"
    }

    private func iceBody(_ entries: String...) -> String {
        Cfg.body(("ice", "[" + entries.joined(separator: ",") + "]"))
    }

    func testAStructuredTurnEntryIsReadFieldByField() throws {
        let entry = try XCTUnwrap(frame(iceBody(iceEntry())).payload.iceServers.first)
        XCTAssertEqual(entry.scheme, "turn")
        XCTAssertEqual(entry.host, "turn.example.invalid")
        XCTAssertEqual(entry.port, 3_478)
        XCTAssertEqual(entry.username, "\(Cfg.iat):abcd")
        XCTAssertEqual(entry.credential, Cfg.credential)
        XCTAssertNil(entry.transport)
        XCTAssertNil(entry.expiresAt)
        let secured = try XCTUnwrap(frame(iceBody(iceEntry(("t", "\"turns\""), ("p", "443"), ("tr", "\"tcp\""), ("x", "\(Cfg.exp)")))).payload.iceServers.first)
        XCTAssertEqual(secured.transport, "tcp")
        XCTAssertEqual(secured.expiresAt, Cfg.exp)
        let stun = try XCTUnwrap(frame(iceBody(iceEntry(("t", "\"stun\""), ("u", nil), ("c", nil)))).payload.iceServers.first)
        XCTAssertNil(stun.username, "a stun entry has nowhere to use either half")
        XCTAssertNil(stun.credential)
        XCTAssertNil(stun.expiresAt)
        // An empty transport is read as absent, which is how the generator writes a field the operator left
        // unset; `udp` and `tcp` are the only values it will carry a value for.
        let unset = try frame(iceBody(iceEntry(("tr", "\"\""))))
        XCTAssertNil(unset.payload.iceServers.first?.transport)
        XCTAssertEqual(try XCTUnwrap(frame(iceBody(iceEntry(("tr", "\"udp\"")))).payload.iceServers.first?.transport), "udp")
    }

    func testAnIceEntryIsRefusedBeforeItCouldBecomeAFallbackAddress() throws {
        // Every leg here exists because the call path behind this list has a hardcoded relay under it: an entry
        // that arrives with its port or its credentials missing must not be repaired into a guess, because a
        // guessed address returns the device to the upstream server while the user believes they are on ours.
        refused(iceBody(iceEntry(("p", nil))), .icePortInvalid, "port is mandatory, never defaulted")
        refused(iceBody(iceEntry(("p", "0"))), .icePortInvalid)
        refused(iceBody(iceEntry(("p", "65536"))), .icePortInvalid)
        refused(iceBody(iceEntry(("p", "\"443\""))), .icePortInvalid, "a port written as text is not a port")
        refused(iceBody(iceEntry(("p", "443.0"))), .icePortInvalid, "an exponent is a different claim")
        refused(iceBody(iceEntry(("t", nil))), .iceSchemeUnknown)
        refused(iceBody(iceEntry(("t", "\"foo\""))), .iceSchemeUnknown)
        refused(iceBody(iceEntry(("t", "7"))), .iceSchemeUnknown, "a number is not a scheme either")
        refused(iceBody("[\"turn\",\"turn.example.invalid\",3478]"), .iceEntryShapeInvalid, "an array is not an entry")
        refused(iceBody("\"turn.example.invalid\""), .iceEntryShapeInvalid)
        refused(iceBody(iceEntry(("h", nil))), .iceEntryShapeInvalid)
        refused(iceBody(iceEntry(("tr", "\"sctp\""))), .iceTransportUnknown)
        refused(iceBody(iceEntry(("u", nil))), .iceCredentialsMissing)
        refused(iceBody(iceEntry(("c", nil))), .iceCredentialsMissing)
        refused(iceBody(iceEntry(("u", nil), ("c", nil))), .iceCredentialsMissing)
        refused(iceBody(iceEntry(("t", "\"stun\""))), .iceCredentialsNotAllowed,
                "credentials on a stun entry mean the two sides disagree about what `t` means")
        refused(iceBody(iceEntry(("u", "\"abcd\""))), .iceUsernameMalformed, "the expiry has to come first")
        refused(iceBody(iceEntry(("u", "\"\(Cfg.iat):abcd:extra\""))), .iceUsernameMalformed)
        refused(iceBody(iceEntry(("u", "\"1234567890123:abcd\""))), .iceUsernameMalformed, "thirteen digits is past the ceiling")
        refused(iceBody(iceEntry(("u", "\":abcd\""))), .iceUsernameMalformed)
        refused(iceBody(iceEntry(("u", "\"\(Cfg.iat):\""))), .iceUsernameMalformed)
        refused(iceBody(iceEntry(("c", "\"AAAAAAAAAAAAAAAAAAAAAAAAAA\""))), .iceCredentialMalformed,
                "url-safe without padding is how this wire carries keys, not how coturn carries this")
        refused(iceBody(iceEntry(("c", "\"AAAAAAAAAAAAAAAAAAAAAA\""))), .iceCredentialMalformed,
                "twenty bytes cannot be spelled without their padding here")
        let nineteen = Data(repeating: 65, count: 19).base64EncodedString()
        refused(iceBody(iceEntry(("c", "\"\(nineteen)\""))), .iceCredentialMalformed, "nineteen bytes is not HMAC-SHA1")
        // An expiry is read for every scheme, including the entry that carries no credentials at all: an
        // `x` of zero is not a missing value but an impossible one, and downstream readers disagree about
        // whether it means "already expired" or "never expires".
        refused(iceBody(iceEntry(("x", "0"))), .iceExpiryInvalid)
        refused(iceBody(iceEntry(("x", "\"1\""))), .iceExpiryInvalid)
        refused(iceBody(iceEntry(("x", "\(PopopxServerConfigLimits.maximumCounterValue + 1)"))), .iceExpiryInvalid)
        refused(iceBody(iceEntry(("t", "\"stun\""), ("u", nil), ("c", nil), ("x", "0"))), .iceExpiryInvalid)
        // The domain rule stops at the rosters a device dials. The generator applies none to `ice`
        // (`models.py:266-365`) and its shipped cluster names `turn.example.net` (`cluster.json:59`), so an
        // admission check here would refuse every real frame over a host this build never contacts — and take
        // the SMP roster signed beside it down with it.
        let offBrand = try XCTUnwrap(
            frame(iceBody(iceEntry(("h", "\"turn.example.net\"")))).payload.iceServers.first
        )
        XCTAssertEqual(offBrand.host, "turn.example.net", "an unbranded TURN host parses and is kept")
        refused(iceBody(iceEntry(("h", "\"turn_example\""))), .entryHostInvalid, "the shape rules still run")
        refused(iceBody(iceEntry(("h", "\".turn.example.net\""))), .entryHostInvalid)
        refused(iceBody(iceEntry(("h", "\"turn\""))), .entryHostInvalid, "one label is not a host")
        refused(iceBody(iceEntry(("h", "\"turn.example.net:443\""))), .entryHostInvalid,
                "a port in the host field would assemble a second server out of one signed value")
    }

    func testTheIceListIsKeptWholeAndNotDialed() throws {
        // Ruling B, recorded rather than smoothed over: an entry parses completely and is kept on the payload,
        // and deliberately no call path reads it in this round. The hardcoded relay it would replace is
        // `WebRTCClient.swift:92-94`, which presets STUN only, and the value chain at
        // `WebRTCClient.swift:144`: `iceServers ?? getWebRTCIceServers() ?? injectedTurnIceServers() ??
        // defaultIceServers`. The injected relay is built only from credentials that arrive through the
        // git-ignored `Local.xcconfig`, never from this repository, so a missing one falls back to STUN.
        // That is why every leg above refuses instead of defaulting.
        let entry = try XCTUnwrap(frame(iceBody(iceEntry(("t", "\"turns\""), ("p", "443"), ("tr", "\"tcp\"")))).payload.iceServers.first)
        XCTAssertEqual(entry.credential, Cfg.credential, "the credential is carried intact or the entry is refused")
        XCTAssertEqual(entry.username, "\(Cfg.iat):abcd")
        XCTAssertEqual(entry.port, 443)
    }

    // MARK: - Policy

    func testThePolicyBlockIsReadAsFiveMandatoryValues() throws {
        let policy = try frame(Cfg.body()).payload.policy
        XCTAssertEqual(policy.ack, true, "the wire spelling of the flag is the string `on`")
        XCTAssertEqual(policy.minSeq, 1)
        XCTAssertEqual(policy.installWindowSeconds, 3_600)
        XCTAssertEqual(policy.rolloutPercent, 100)
        XCTAssertEqual(policy.ttlSeconds, 604_800)
        let off = try frame(Cfg.body(("pol", Cfg.policy(("ack", "\"off\""))))).payload.policy
        XCTAssertEqual(off.ack, false)
        // A JSON boolean is accepted because the generator's own reader accepts it
        // (`models.py:139-144` takes `True`/`False` beside `on`/`off`); a number is not, and neither is prose.
        XCTAssertEqual(try frame(Cfg.body(("pol", Cfg.policy(("ack", "true"))))).payload.policy.ack, true)
        XCTAssertEqual(try frame(Cfg.body(("pol", Cfg.policy(("ack", "false"))))).payload.policy.ack, false)
        refused(Cfg.body(("pol", Cfg.policy(("ack", "1")))), .policyAckInvalid, "a truthy number is a different agreement")
        refused(Cfg.body(("pol", Cfg.policy(("ack", "\"yes\"")))), .policyAckInvalid)
        refused(Cfg.body(("pol", Cfg.policy(("ack", "\"\"")))), .policyAckInvalid)
        for (key, expected) in [
            ("ack", PopopxServerConfigRejection.policyAckInvalid),
            ("ms", .policyMinSeqInvalid),
            ("iw", .policyInstallWindowInvalid),
            ("ro", .policyRolloutInvalid),
            ("ttl", .policyTtlInvalid),
        ] {
            refused(Cfg.body(("pol", Cfg.policy((key, nil)))), expected, "\(key) is not optional")
        }
        refused(Cfg.body(("pol", nil)), .policyMissing)
        refused(Cfg.body(("pol", "\"ack=on\"")), .policyMissing)
        refused(Cfg.body(("pol", "[]")), .policyMissing)
        refused(Cfg.body(("pol", Cfg.policy(("ms", "0")))), .policyMinSeqInvalid)
        refused(Cfg.body(("pol", Cfg.policy(("iw", "0")))), .policyInstallWindowInvalid)
        refused(Cfg.body(("pol", Cfg.policy(("ttl", "0")))), .policyTtlInvalid)
    }

    func testTheRolloutGateIsTheOnlyClientSideBoundAndTheAliasIsTheRealOne() throws {
        refused(Cfg.body(("pol", Cfg.policy(("ro", "0")))), .policyRolloutInvalid)
        refused(Cfg.body(("pol", Cfg.policy(("ro", "101")))), .policyRolloutInvalid, "one percent past the ceiling")
        refused(Cfg.body(("pol", Cfg.policy(("ro", "\"100\"")))), .policyRolloutInvalid)
        // `rollout` is how the operator's prose spells the field and how an earlier draft of this reader
        // accepted it. The wire carries no such key: the generator writes `ro` (`models.py:382`), so tolerating
        // the long form would mean accepting a body the service refuses to sign while reading no gate at all.
        refused(Cfg.body(("pol", Cfg.policy(("ro", nil), ("rollout", "100")))), .policyRolloutInvalid)
        // `install_window` is the one alias the generator actually reads (`models.py:523`), so it is the one
        // tolerance this reader keeps — and it is kept under test, which is what tells us if it stops being real.
        let aliased = try frame(Cfg.body(("pol", Cfg.policy(("iw", nil), ("install_window", "60"), ("ack", "\"off\""))))).payload.policy
        XCTAssertEqual(aliased.installWindowSeconds, 60)
        XCTAssertEqual(aliased.ack, false)
        // Only `ro` gets a client-side bound, because only `ro` is bounded by the generator while decoding:
        // the install window and the ttl ranges are enforced at signing time, and a device that enforced them
        // too could refuse a frame that was legal the moment it was made.
        let wide = try frame(Cfg.body(("pol", Cfg.policy(("iw", "1000000000"), ("ttl", "1000000000"))))).payload.policy
        XCTAssertEqual(wide.installWindowSeconds, 1_000_000_000)
        XCTAssertEqual(wide.ttlSeconds, 1_000_000_000)
    }

    // MARK: - Decision arithmetic, which needs no key

    /// The floor in force is `max(stored, ms - 1)`, so `WIRE.md:929-931` ("a generation below the floor is
    /// refused even if it verifies") is what runs, and the contradictory `:935-938` — which describes the
    /// lever as lowering every floor to `ms - 1` — is deliberately not implemented: lowering is the replay
    /// hole. The legs below are the two directions of that ratchet.
    private func classify(generation seq: Int, atFloor floor: Int?, revokedAbove ms: String? = nil, broken: [String] = []) throws -> PopopxServerConfigSignalHandler.Decision {
        PopopxServerConfigSignalHandler.classify(
            frame: try frame(Cfg.body(("seq", "\(seq)"), ("pol", ms.map { Cfg.policy(("ms", $0)) } ?? Cfg.policy()))),
            state: PopopxServerConfigDecisionState(floors: floor.map { [Cfg.kid: $0] } ?? [:], broken: broken)
        )
    }

    func testAFrameIsMeasuredAgainstTheFloorItsOwnPolicyLeaves() throws {
        // Behind the device: a withdrawal of generation 9 cannot reopen a device that already acted on 12.
        // The corrected roster in that sequence always carries a higher generation, so refusing this frame
        // costs the operator nothing they can do another way.
        switch try classify(generation: 9, atFloor: 12, revokedAbove: "9") {
        case .frame: XCTFail("a withdrawal of generation 9 reopened a device that had already moved to 12")
        case let .stale(refused): XCTAssertEqual(refused.payload.seq, 9)
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        // Ahead of the device: the same lever raises the bar, and the generation that raises it still lands.
        switch try classify(generation: 13, atFloor: 12, revokedAbove: "13") {
        case .frame: break
        case .stale: XCTFail("the corrected generation after a withdrawal was refused by the baseline it declares")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        // Beyond what the generator can emit — its encoder cannot put `ms` above its own `seq`
        // (`WIRE.md:937-938`) — so this is the tolerance for a hand-edited or foreign signer: a declared
        // baseline binds even when the number arrived inside a frame that contradicts itself.
        switch try classify(generation: 8, atFloor: 5, revokedAbove: "20") {
        case .stale: break
        case .frame: XCTFail("generation 8 installed itself under a baseline of 19")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        switch try classify(generation: 7, atFloor: 12, revokedAbove: "9") {
        case .stale: break
        case .frame: XCTFail("generation 7 installed itself over a device holding generation 12")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        // A hole in the numbering is not a downgrade: generations are not consecutive, because the operator
        // reserves numbers and abandons them.
        switch try classify(generation: 11, atFloor: 3) {
        case .frame: break
        case .stale: XCTFail("generation 11 was refused over a device at generation 3")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        // An unknown key starts at zero, which is what admits its first generation.
        switch try classify(generation: 7, atFloor: nil) {
        case .frame: break
        case .stale: XCTFail("a first generation from a key never seen before was not installed")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        // The hole this closes, stated because it is the reason the lever only goes one way: the shipped
        // cluster signs `min_seq: 1`, so `ms - 1` is zero and the stored floor is the only thing left
        // standing. Under `min` that comparison returned zero for every frame, which made the floor inert and
        // let the holder of the signing key replay any generation that had not yet expired back onto a device
        // that had already moved past it.
        switch try classify(generation: 7, atFloor: 12) {
        case .frame: XCTFail("an older generation replayed itself onto a device holding generation 12")
        case .stale: break
        case let .refused(reason): XCTFail(reason.rawValue)
        }
    }

    func testABrokenGenerationIsStaleWhileItsSuccessorLands() throws {
        // The breaker suppresses exactly the generation that was applied and then rolled back. Wiping every
        // generation from that key instead would leave the device unable to accept the corrected roster the
        // operator signs next.
        switch try classify(generation: 7, atFloor: 6, broken: ["\(Cfg.kid)|7"]) {
        case .stale: break
        case .frame: XCTFail("a rolled-back generation was offered again and installed")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        switch try classify(generation: 8, atFloor: 6, broken: ["\(Cfg.kid)|7"]) {
        case .frame: break
        case .stale: XCTFail("the generation after a rollback was refused because of it")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
        // A different key's disaster is not this key's, which is what lets a rotation escape a breaker that
        // was set before the rotation happened.
        switch try classify(generation: 7, atFloor: 6, broken: ["k-0000000000|7"]) {
        case .frame: break
        case .stale: XCTFail("another key's broken generation suppressed this one")
        case let .refused(reason): XCTFail(reason.rawValue)
        }
    }

    func testDecideRefusesOnVerificationBeforeItConsidersAnyFloor() {
        // A forged frame is never classified by the generation it claims, whatever the device holds. The stale
        // and broken legs above go through `classify` because no test target can sign: reaching them through
        // `decide` would require raising a floor, and a floor raised from a test would leave this device
        // refusing every frame that arrived after it.
        switch PopopxServerConfigSignalHandler.decide(text: Cfg.forged, now: Cfg.now, state: .init(floors: [Cfg.kid: 12])) {
        case let .refused(reason):
            XCTAssertEqual(reason, .signatureNotVerifying)
        case .stale, .frame:
            XCTFail("an unsigned frame was classified by its generation rather than by its signature")
        }
    }

    // MARK: - Who may be acknowledged

    func testAGroupOrABroadcastChannelNeverSendsAReceipt() {
        // Item 2 of the brief, stated once instead of four times: a cluster may be delivered to a group or a
        // broadcast channel and installed there, but the receipt only ever goes back down a one-to-one with the
        // config bot. Four call sites are four chances to drift, and a drift in this one is a receipt storm
        // aimed at every member of every group the device is in.
        let asking = PopopxServerConfigPolicy(ack: true, minSeq: 1, installWindowSeconds: 3_600, rolloutPercent: 100, ttlSeconds: 604_800)
        let silent = PopopxServerConfigPolicy(ack: false, minSeq: 1, installWindowSeconds: 3_600, rolloutPercent: 100, ttlSeconds: 604_800)
        let direct = PopopxServerConfigSignalHandler.Source(chatType: .direct, chatId: 1)
        let group = PopopxServerConfigSignalHandler.Source(chatType: .group, chatId: 1)
        XCTAssertTrue(PopopxServerConfigSignalHandler.owesReceipt(policy: asking, source: direct))
        XCTAssertFalse(PopopxServerConfigSignalHandler.owesReceipt(policy: asking, source: group),
                       "a group member's config bot is not this device's contact")
        XCTAssertFalse(PopopxServerConfigSignalHandler.owesReceipt(policy: silent, source: direct))
        XCTAssertFalse(PopopxServerConfigSignalHandler.owesReceipt(policy: silent, source: group))
        // The two halves stay independent, because they are read from different places: `ack` comes from the
        // signed body and the conversation from the row the line arrived in. A group that is also the device's
        // own chat must still be silent, and a one-to-one that the operator never asked must not answer.
        XCTAssertTrue(direct.maySendReceipt)
        XCTAssertFalse(group.maySendReceipt)
        XCTAssertTrue(asking.ack)
        XCTAssertFalse(silent.ack)
        // The staged record carries the kind as well as the number, because a group's `apiId` and a contact's
        // `apiId` are different namespaces that overlap as integers: routing on the bare number can answer in
        // the wrong conversation.
        XCTAssertEqual(PopopxServerConfigStagedFrame(segment: Cfg.forged, chatType: .group, chatId: 1, receivedAt: Date()).chatType, .group)
        XCTAssertNotEqual(
            PopopxServerConfigPendingAck(kid: Cfg.kid, seq: 7, bodyHash: nil, chatType: .direct, chatId: 1).claimKey,
            PopopxServerConfigPendingAck(kid: Cfg.kid, seq: 7, bodyHash: nil, chatType: .group, chatId: 1).claimKey,
            "two conversations with the same number are two receipts"
        )
    }

    // MARK: - Merge, ownership half

    func testReMergingAnInstalledURIKeepsTheTableStableAndDropsOnlyTheOwnedRow() throws {
        // `mergedServers` short-circuits once the URI is already in the table, which is the branch a
        // redelivered frame lands on: without it every retry would rewrite the server table and reopen the
        // probe window. It is also the only branch that needs no core — placing a brand new row asks the agent
        // to parse the URI, and that leg is exercised out of process instead.
        //
        // What this does pin is ownership: a row this device introduced is removed, and everything the user has
        // is copied through, `preset` rows included.
        let installed = "smp://\(keyHash)@\(cluster)"
        let owned = "smp://\(keyHash)@smp0.popopx.chat"
        let kept = "smp://BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB@someone.else"
        // A row the user typed themselves: not preset, not introduced by this mechanism. It is the case
        // that separates "we do not own it" from "the core marked it default", so it needs its own row.
        let manual = "smp://CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC@user.chose.this"
        let row = UserOperatorServers(
            operator: nil,
            smpServers: [
                UserServer(server: installed, preset: false, tested: nil, enabled: true, deleted: false),
                UserServer(server: owned, preset: false, tested: nil, enabled: true, deleted: false),
                UserServer(server: manual, preset: false, tested: nil, enabled: true, deleted: false),
                UserServer(server: kept, preset: true, tested: nil, enabled: true, deleted: false),
            ],
            xftpServers: [],
            chatRelays: []
        )
        let merged = try XCTUnwrap(
            PopopxServerConfigSignalHandler.mergedServers([row], adding: [installed], replacingOwned: [owned])
        )
        let servers = try XCTUnwrap(merged.servers.first?.smpServers)
        XCTAssertEqual(merged.introduced, [], "a redelivered URI is not a new row")
        XCTAssertEqual(servers.map(\.server), [installed, manual, kept], "only the URI this device introduced is dropped")
        XCTAssertTrue(servers.contains(where: { $0.server == manual && !$0.preset && $0.enabled }),
                      "a row the user added is never ours to remove")
        XCTAssertTrue(servers.contains(where: { $0.server == kept && $0.preset }),
                      "the core's own default rows are not ours to clean")
        XCTAssertEqual(merged.servers.first?.xftpServers.count, 0)
        // Ownership is a list this mechanism maintains, not a property of a row: a URI that was neither inserted
        // now nor introduced before stays exactly where the user put it, and saying so again does not make it
        // ours — `installed` here is redelivered, not newly inserted, so repeating its name claims nothing, and
        // neither does naming the manual row. Ownership then persists across a redelivery: a row this mechanism
        // introduced earlier and the new roster still names stays ours, which is what keeps a rotation from
        // deleting and re-adding the same server — and with it the core's stored test result for that row.
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.ownedURIs(after: merged, requested: [owned, manual, installed], previouslyOwned: [owned]),
            [owned],
            "a redelivered URI and a manual row were neither inserted now nor ours before"
        )
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.ownedURIs(after: merged, requested: [owned, manual, installed], previouslyOwned: [owned, installed]),
            [owned, installed],
            "a row the roster still names stays ours once it was ours before"
        )
    }

    // MARK: - Merge, hostname half

    /// The preset table's own compact spelling (six hostname-only SMP rows, padded keys) against the
    /// same machines as the core ships them (`Presets.hs:70-75`: the same keys plus each server's onion
    /// mirror, dialled on `:443`). String equality appended six rows the core then refused as duplicate
    /// servers; the host comparison must keep the shipped rows and introduce nothing.
    private var shippedCluster: [(host: String, key: String, onion: String)] {
        [
            ("smp1.example.invalid", "GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU=", "sasfftgfnmbvgjejmq5622ch4hwflyg4louluoefdpohmzhjmzu6izxg.onion"),
            ("smp2.example.invalid", "NnstsuV7iAOdee0Iz-XNiQ6qiRxZWqwPtg4UMp0BFGE=", "g4puhdy5j4zga33b7yjef43hbp5vntvozdpndcx4pdxqa72q6kkzjsj2.onion"),
            ("smp3.example.invalid", "gFwYIGafzfT5NYRauqgw3FW11eyp3JYO4l9tb6RHyO4=", "nntx2maat7p5g77g6vrryg4pwrvvwj3h34yqkx3douhfkj7kyna667qu.onion"),
            ("smp4.example.invalid", "MIyZUeyGqx-B4mOiDYh3vAQSYIqstEyVBygM9bWSEjQ=", "wmvotfimh3v6j5jtgrhazbq3yrp5lwipuudz3z7dswsu45yixk7twxk5.onion"),
            ("smp5.example.invalid", "iH-qnYDGmAxKFcPznVZQi73_GeUd4LJA-YWCqumiv0Q=", "4nymhc55mgoqng2kgmtlwfsze5cqutehoqcckb3vqap33wqrjsasgsyi.onion"),
            ("smp6.example.invalid", "ccZucglp4sc8syDAeUvDT4SEt_GsJaxYzT7LCi7i0P8=", "3x34q7lui2nymfinvonpryphgisu7mll7iabxta2pvatjr2qxikvgdvg.onion"),
        ]
    }

    func testTheShippedCompactRosterMergesIntoThePresetTableWithoutDuplicates() throws {
        let presetRow = UserOperatorServers(
            operator: nil,
            smpServers: shippedCluster.map { entry in
                UserServer(server: "smp://\(entry.key)@\(entry.host),\(entry.onion):443",
                           preset: true, tested: nil, enabled: true, deleted: false)
            },
            xftpServers: [],
            chatRelays: []
        )
        let compact = shippedCluster.map { "smp://\($0.key)@\($0.host)" }
        let merge = try XCTUnwrap(
            PopopxServerConfigSignalHandler.mergedServers([presetRow], adding: compact, replacingOwned: [])
        )
        XCTAssertEqual(merge.introduced, [], "the compact spelling names servers the table already has")
        XCTAssertEqual(merge.servers, [presetRow], "the full preset rows stay in place, nothing is appended")
        // The refusal the core raised was "one machine named twice". Its structural form: no two rows
        // in the merged table share a clearnet host.
        let hostSets = merge.servers.flatMap { $0.smpServers }.map {
            PopopxServerConfigSignalHandler.clearnetHostnames($0.server)
        }
        XCTAssertEqual(hostSets.count, shippedCluster.count)
        for i in hostSets.indices {
            for j in hostSets.indices where j > i {
                XCTAssertTrue(hostSets[i].isDisjoint(with: hostSets[j]),
                              "rows \(i) and \(j) name the same clearnet host")
            }
        }
    }

    func testTheHostComparisonIgnoresKeyPortCaseAndOnionMirror() {
        let uri = { (suffix: String) in "smp://\(self.keyHash)@\(suffix)" }
        XCTAssertEqual(PopopxServerConfigSignalHandler.clearnetHostnames(uri("smp1.example.invalid")),
                       ["smp1.example.invalid"])
        XCTAssertEqual(PopopxServerConfigSignalHandler.clearnetHostnames(uri("smp1.example.invalid,\(Cfg.onion):443")),
                       ["smp1.example.invalid"], "the onion mirror and the cluster port are not part of the name")
        XCTAssertEqual(PopopxServerConfigSignalHandler.clearnetHostnames(uri("SMP1.EXAMPLE.INVALID,ABC.ONION")),
                       ["smp1.example.invalid"], "DNS case is not an identity")
        // Control: distinct machines stay distinct, and the same machine keeps agreeing across spellings —
        // including the one the shipped preset rows now carry.
        XCTAssertTrue(
            PopopxServerConfigSignalHandler.clearnetHostnames(uri("smp1.example.invalid"))
                .isDisjoint(with: PopopxServerConfigSignalHandler.clearnetHostnames(uri("smp2.example.invalid")))
        )
        XCTAssertFalse(
            PopopxServerConfigSignalHandler.clearnetHostnames(uri("smp1.example.invalid"))
                .isDisjoint(with: PopopxServerConfigSignalHandler.clearnetHostnames(uri("smp1.example.invalid,\(Cfg.onion):443")))
        )
    }

    /// A frame names hosts, never ports; the address the device installs must still say `:443`
    /// explicitly. `ServerAddress.uri` ignores its `port` property, so a row assembled from it alone is
    /// port-less and the core dials its native 5223 — a socket no POPOPX node serves any more.
    func testAnInstalledServerAddressCarriesTheClusterPort() throws {
        let key = "GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU="
        let dual = try PopopxServerConfigHost.entry([key, "smp1.example.invalid", Cfg.onion]).get()
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.serverURI(for: dual),
            "smp://\(key)@smp1.example.invalid,\(Cfg.onion):443",
            "the port goes after the whole host list, which is where the core parses it"
        )
        // Control: a compact entry (no onion, key unpadded as the signature carries it) names the same
        // port; the two spellings must not disagree about the socket.
        let compact = try PopopxServerConfigHost.entry(["GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU", "smp9.example.invalid"]).get()
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.serverURI(for: compact),
            "smp://\(key)@smp9.example.invalid:443"
        )
    }

    /// The published roster is host-only, but the cluster now listens on 443 and a hand-edited roster may
    /// write the port out. Both spellings must name the same entry, and any other port must still be
    /// refused, so the host field cannot smuggle a transport it was not given.
    func testAFrameHostMaySpellTheClusterPortOnly() throws {
        let key = "GYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU="
        let portless = try PopopxServerConfigHost.entry([key, "smp1.example.invalid", Cfg.onion]).get()
        let spelled = try PopopxServerConfigHost.entry([key, "smp1.example.invalid:443", Cfg.onion]).get()
        XCTAssertEqual(spelled, portless)
        XCTAssertEqual(spelled.host, "smp1.example.invalid", "the port is normalised away, the name is kept")
        switch PopopxServerConfigHost.entry([key, "smp1.example.invalid:5223"]) {
        case .success:
            XCTFail("a port the cluster does not serve was accepted")
        case let .failure(reason):
            XCTAssertEqual(reason, .entryHostInvalid)
        }
    }

    func testTheShippedCompactRosterFitsTheWireAndParses() throws {
        // The roster a fresh install is configured against: six SMP, two XFTP, two NTF and one TURN
        // entry. The body is the larger side of the compressed pair, so a body inside the segment
        // ceiling is the half this process can measure without a compressor: it is 1023 characters
        // here, one under the 1024-scalar ceiling, and the deflated segment travels beside its
        // 86-character signature inside that same budget.
        let roster = { (entries: [(String, String)]) in
            "[" + entries.map { "[\(Cfg.pair($0.0, key: $0.1))]" }.joined(separator: ",") + "]"
        }
        let body = Cfg.body(
            ("smp", roster(shippedCluster.map { ($0.host, $0.key) })),
            ("xftp", roster([
                ("xftp1.example.invalid", "bbSEYyZy6BOserMw5LJXcavk9Ugf3Cp-6vuyZjMwEB8="),
                ("xftp6.example.invalid", "Ur6zH3Sg9RH2y1FpNDN7jpiv6G-W44N5CbvMnYh5Kp4="),
            ])),
            ("ntf", roster([
                ("ntf1.example.invalid", "aZ6x54Yusmd0WYj4k9uFoWPCJPheM0BHOSxRe5t-Ei3="),
                ("ntf2.example.invalid", "GrS5SBHOj-v5NNzxZgg4YMJB9sI0lzahTRs7XiX97Bc="),
            ])),
            ("ice", "[" + iceEntry(("t", "\"turn\""), ("h", "\"turn1.example.invalid\""), ("p", "5349"),
                                   ("u", "\"\(Cfg.iat):abcd\""), ("c", "\"\(Cfg.credential)\""),
                                   ("tr", "\"udp\"")) + "]")
        )
        let parsed = try frame(body)
        XCTAssertEqual(parsed.payload.smpServers.map(\.host), shippedCluster.map(\.host))
        XCTAssertEqual(parsed.payload.xftpServers.count, 2)
        XCTAssertEqual(parsed.payload.notificationServers.count, 2)
        XCTAssertEqual(parsed.payload.iceServers.first?.host, "turn1.example.invalid")
        XCTAssertLessThanOrEqual(body.utf8.count, PopopxServerConfigLimits.maximumSegmentCharacters,
                                 "the compact roster has to fit the wire budget")
    }

    /// The shipped placeholder roster is what a fresh install dials (`Presets.hs`), and a signed frame
    /// names the same machines — so every SMP host a frame carries has to be one this device admits.
    /// The ceiling is ten SMP entries while the preset table offers thirteen, which is exactly why the
    /// generator splits its roster into the broadcast `entry` block and a `full` block it never signs.
    func testAFrameFromTheShippedClusterNamesServersThisDeviceAdmits() throws {
        // The first ten of the thirteen SMP rows `Presets.hs` ships (`smp1`…`smp8`, `s1`…`s5`).
        let shipped = ["smp1", "smp2", "smp3", "smp4", "smp5", "smp6", "smp7", "smp8", "s1", "s2"]
            .map(Cfg.host)
        XCTAssertEqual(shipped.count, PopopxServerConfigLimits.maximumSMPServerEntries)
        for host in shipped {
            XCTAssertTrue(PopopxServerConfigHost.isAdmitted(host),
                          "\(host) is outside the domains this build admits")
        }
        let cluster = try frame(Cfg.body(
            ("smp", Cfg.roster(shipped)),
            ("xftp", Cfg.roster([Cfg.host("xftp1"), Cfg.host("xftp6")])),
            ("ntf", Cfg.roster([Cfg.host("ntf1"), Cfg.host("ntf2")]))
        ))
        XCTAssertEqual(cluster.payload.smpServers.map(\.host), shipped)
        XCTAssertEqual(cluster.payload.xftpServers.map(\.host), [Cfg.host("xftp1"), Cfg.host("xftp6")])
        XCTAssertEqual(cluster.payload.notificationServers.count, 2)
        // The roster sits exactly at the ceiling, so the next shipped name cannot join the same frame.
        refused(Cfg.body(("smp", Cfg.roster(shipped + [Cfg.host("s3")]))), .smpRosterTooLarge,
                "ten SMP names fill the frame and an eleventh does not fit")
        // The shipped TURN name is outside every domain this device dials servers in, and it has to
        // survive: an `ice` entry is an address handed to the transport, not a server of ours.
        let withTurn = try frame(Cfg.body(
            ("smp", Cfg.roster(shipped)),
            ("ice", Cfg.ice(iceEntry(("t", "\"turns\""), ("h", "\"turn.example.net\""), ("p", "443"), ("tr", "\"tcp\""))))
        ))
        XCTAssertEqual(withTurn.payload.smpServers.count, 10)
        XCTAssertEqual(withTurn.payload.iceServers.first?.host, "turn.example.net")
    }

    // MARK: - Probe matcher

    private func row(_ host: String, connected: Int, errors: Int) -> SMPServerSummary {
        SMPServerSummary(
            smpServer: host,
            known: true,
            sessions: ServerSessions(ssConnected: connected, ssErrors: errors, ssConnecting: 0),
            subs: nil,
            stats: nil
        )
    }

    func testTheProbeReadsOnlyRowsBelongingToTheIntroducedCluster() {
        let uri = "smp://\(keyHash)@\(cluster)"

        // Another host's errors must not decide this cluster's verdict: the table is shared, and a rollback
        // triggered by somebody else's server would restore a configuration that was working.
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(rows: [row("other.example.invalid", connected: 0, errors: 7)], uri: uri),
            .inconclusive
        )
        // Control for the matcher: the same counters on the introduced host do read as unreachable, so the
        // line above is a matching rule and not a function that answers nothing.
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(rows: [row(cluster, connected: 0, errors: 4)], uri: uri),
            .unreachable
        )
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(rows: [row(cluster, connected: 1, errors: 9)], uri: uri),
            .reachable, "a live session outranks the error count, which is what keeps a transient failure from rolling back"
        )
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(rows: [row(cluster, connected: 0, errors: 0)], uri: uri),
            .inconclusive, "silence is not failure"
        )
        XCTAssertEqual(PopopxServerConfigSignalHandler.judge(rows: [], uri: uri), .inconclusive)
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(rows: [row(uri, connected: 3, errors: 0)], uri: uri),
            .reachable, "the exact URI is tried before the hostnames"
        )
    }

    func testTheFirstRowThatCarriesCountersDecidesRatherThanTheWorstRow() {
        // A cluster reached through several names reports one row per name. The rule is the first row with
        // counters, not an aggregate, so a working alias outranks a dead one. Recording it as a test
        // because the alternative — any dead alias forcing a rollback — would make the window depend on
        // which name the agent happened to try first.
        let uri = "smp://\(keyHash)@smp1.popopx.chat,smp2.popopx.chat"
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(
                rows: [row("smp1.popopx.chat", connected: 2, errors: 5), row("smp2.popopx.chat", connected: 0, errors: 9)],
                uri: uri
            ),
            .reachable
        )
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(
                rows: [row("smp2.popopx.chat", connected: 0, errors: 9), row("smp1.popopx.chat", connected: 2, errors: 0)],
                uri: uri
            ),
            .unreachable, "the order the agent reported the rows in is the order that decides — see the comment above"
        )
    }

    func testAHostnameThatOnlyContainsOursDoesNotAnswerForTheCluster() {
        let uri = "smp://\(keyHash)@smp1.popopx.chat"
        // `SMPServerSummary.smpServer` is written by the core and its spelling is not defined anywhere in
        // this repository's Swift sources, which is why the matcher accepts the hostname as well as the
        // whole URI — after the port the core appends is stripped, and compared exactly. It is not
        // `contains`, and this is the row that proves the difference: `smp1.popopx.chat.our` embeds one of
        // our names without being one of ours, so it must not be read as evidence either way. A substring
        // matcher would have let that row answer for the cluster, and the two ways it could answer were
        // both unacceptable — a `reachable` from a server we never installed would leave a broken
        // configuration permanently in place, and an `unreachable` would roll a working one back because
        // somebody else went down. The second was the worse half, since a hostile row can always report
        // success, so what exactness really buys is visible here: an ambiguous read is inconclusive, the
        // window stays open, and a later poll or a relaunch settles it. Rows that do match are covered by
        // `testTheProbeReadsOnlyRowsBelongingToTheIntroducedCluster`.
        XCTAssertEqual(
            PopopxServerConfigSignalHandler.judge(rows: [row("smp1.popopx.chat.our", connected: 0, errors: 3)], uri: uri),
            .inconclusive
        )
    }
}

// MARK: - The pure logic behind the five repairs

/// Bug 1's pure half. The old control returned early on a tap that landed on the current option, so the
/// first option (the default) answered nothing at all; the repair answers every tap and only writes the
/// binding on a real change. These assertions are the arithmetic of that sentence.
final class PopopxSegmentSelectionTests: XCTestCase {
    private enum ReadMode: Hashable {
        case spotlight
        case lineByLine
    }

    func testReTappingTheCurrentOptionIsNotAChange() {
        XCTAssertFalse(PopopxSegmentSelection.changed(from: ReadMode.spotlight, to: .spotlight))
        XCTAssertFalse(PopopxSegmentSelection.changed(from: ReadMode.lineByLine, to: .lineByLine))
    }

    func testTheFirstOptionIsSelectableFromTheSecond() {
        // The reported bug: with the first option selected by default, tapping it did nothing and tapping
        // the second one back did nothing either - the first option was unreachable. Both directions must
        // be changes so the control can land on the first option from anywhere.
        XCTAssertTrue(PopopxSegmentSelection.changed(from: ReadMode.lineByLine, to: .spotlight))
        XCTAssertTrue(PopopxSegmentSelection.changed(from: ReadMode.spotlight, to: .lineByLine))
    }

    func testTheHelperWorksForTheStringTypedCallSites() {
        XCTAssertTrue(PopopxSegmentSelection.changed(from: "a", to: "b"))
        XCTAssertFalse(PopopxSegmentSelection.changed(from: "a", to: "a"))
    }
}

/// Bug 2's pure half: every prerequisite a feature can be missing maps to its own explanation plus one
/// actionable way to the switch. The card is a different thing from an error - a dead end that only says
/// OK is exactly what the repair removed - so the invariants here are "own words" and "always an action".
final class PopopxGuidanceModelTests: XCTestCase {
    func testEveryKindHasItsOwnWordsAndOneWayToTheSetting() {
        var titles = Set<String>()
        var messages = Set<String>()
        for kind in PopopxGuidanceKind.allCases {
            let model = PopopxGuidanceModel.make(kind)
            XCTAssertEqual(model.kind, kind)
            XCTAssertEqual(model.id, kind.rawValue)
            XCTAssertFalse(model.title.isEmpty, "\(kind) has no title")
            XCTAssertFalse(model.message.isEmpty, "\(kind) has no message")
            XCTAssertFalse(model.actionTitle.isEmpty, "\(kind) has no action title")
            XCTAssertTrue(model.opensSystemSettings,
                          "\(kind) must offer the setting; an OK-only alert is the dead end this repair removes")
            XCTAssertFalse(model.symbol.isEmpty, "\(kind) has no SF Symbol")
            XCTAssertTrue(titles.insert(model.title).inserted, "two kinds share the title '\(model.title)'")
            XCTAssertTrue(messages.insert(model.message).inserted, "two kinds share one message")
        }
    }

    func testTheSymbolNamesTheSettingThatIsMissing() {
        XCTAssertEqual(PopopxGuidanceModel.make(.biometricsNotSetUp).symbol, "faceid")
        XCTAssertEqual(PopopxGuidanceModel.make(.biometricsLockedOut).symbol, "faceid")
        XCTAssertEqual(PopopxGuidanceModel.make(.devicePasscodeMissing).symbol, "key")
        XCTAssertEqual(PopopxGuidanceModel.make(.cameraAccess).symbol, "camera")
        XCTAssertEqual(PopopxGuidanceModel.make(.calendarAccess).symbol, "calendar")
    }
}

/// Bug 3's pure half: what each alert class is allowed to do to the message. The destruction boundary was
/// ruled as "camera-class anomalies interrupt, captures keep destroying", and this table is the whole rule.
final class PopopxSecurityAlertClassificationTests: XCTestCase {
    func testCapturesStillDestroy() {
        for alert in [PopopxSecurityAlert.screenshotTaken, .screenCaptured] {
            XCTAssertEqual(alert.classification, .captureDestructive)
            XCTAssertTrue(alert.destroysMessage,
                          "\(alert) must keep destroying: a screenshot or recording is a copy the app cannot stop, not a sensor guess")
        }
    }

    func testLeavingTheForegroundStaysNegotiableThroughTheSettingsSwitch() {
        XCTAssertEqual(PopopxSecurityAlert.leftForeground.classification, .backgroundNegotiable)
        XCTAssertFalse(PopopxSecurityAlert.leftForeground.destroysMessage,
                       "leftForeground is decided by destructiveOnBackground at the call site; the alert itself must not pre-empt it")
    }

    func testEveryCameraClassAlertInterruptsInsteadOfDestroying() {
        let alerts: [PopopxSecurityAlert] = [
            .secondaryFaceDetected,
            .primaryViewerLost,
            .lensGlareDetected,
            .recordingDevice(.cellPhone),
            .recordingDevice(.laptop),
        ]
        for alert in alerts {
            XCTAssertEqual(alert.classification, .cameraInterrupt, "\(alert)")
            XCTAssertFalse(alert.destroysMessage,
                           "\(alert) must mask and ask, never delete: an imperfect sensor is not evidence enough to destroy a message")
        }
    }

    func testOnlyTheCaptureClassEverDestroys() {
        let census: [PopopxSecurityAlert] = [
            .screenshotTaken, .screenCaptured, .leftForeground,
            .secondaryFaceDetected, .primaryViewerLost, .lensGlareDetected,
            .recordingDevice(.camera),
        ]
        XCTAssertEqual(census.filter { $0.destroysMessage }.count, 2,
                       "exactly the two capture cases may destroy; a new camera-class case defaulting to destruction is the bug this pins")
    }
}

/// The unread-secret policy switch: off by default, and the whole decision is one table, so a future caller
/// cannot keep the old always-destroy behaviour by reading `destroysMessage` alone.
final class PopopxSecureSettingsDestructionTests: XCTestCase {
    func testTheDefaultKeepsTheMessageWhenTheAppIsBackgrounded() {
        let settings = PopopxSecureSettings.default
        XCTAssertFalse(settings.destructiveOnBackground,
                       "the switch ships off: leaving the app must not destroy an unread secret message")
        XCTAssertFalse(settings.destroys(on: .leftForeground))
    }

    func testTurningTheSwitchOnRestoresDestroyOnBackground() {
        var settings = PopopxSecureSettings.default
        settings.destructiveOnBackground = true
        XCTAssertTrue(settings.destroys(on: .leftForeground))
    }

    func testCapturesDestroyUnderEitherValueOfTheSwitch() {
        for destructive in [false, true] {
            var settings = PopopxSecureSettings.default
            settings.destructiveOnBackground = destructive
            for alert in [PopopxSecurityAlert.screenshotTaken, .screenCaptured] {
                XCTAssertTrue(settings.destroys(on: alert), "\(alert) with destructiveOnBackground=\(destructive)")
            }
        }
    }

    func testCameraClassAlertsNeverDestroyUnderAnySetting() {
        var settings = PopopxSecureSettings.default
        settings.destructiveOnBackground = true
        let alerts: [PopopxSecurityAlert] = [
            .secondaryFaceDetected, .primaryViewerLost, .lensGlareDetected, .recordingDevice(.cellPhone),
        ]
        for alert in alerts {
            XCTAssertFalse(settings.destroys(on: alert), "\(alert)")
        }
    }
}

/// The keyboard-dismissal table for inbound messages: only a fresh inbound item, an empty draft and a
/// visible keyboard dismiss; anything else leaves the keyboard where the user put it.
final class PopopxComposerKeyboardPolicyTests: XCTestCase {
    private func dismisses(
        before: Int64? = 10,
        after: Int64? = 11,
        rcvNew: Bool = true,
        draft: String = "",
        visible: Bool = true
    ) -> Bool {
        PopopxComposerKeyboardPolicy.dismissesForInbound(
            newestItemIdBefore: before,
            newestItemIdAfter: after,
            newestItemIsRcvNew: rcvNew,
            draft: draft,
            keyboardVisible: visible
        )
    }

    func testANewInboundItemWithAnEmptyDraftDismisses() {
        XCTAssertTrue(dismisses())
        XCTAssertTrue(dismisses(draft: "   \n\t"), "a whitespace-only draft is still an empty draft")
    }

    func testATypedDraftKeepsTheKeyboard() {
        XCTAssertFalse(dismisses(draft: "half a sentence"))
    }

    func testAHiddenKeyboardHasNothingToDismiss() {
        XCTAssertFalse(dismisses(visible: false))
    }

    func testASentEchoOrAnUnchangedItemKeepsTheKeyboard() {
        XCTAssertFalse(dismisses(rcvNew: false), "sent echoes and status updates are not inbound messages")
        XCTAssertFalse(dismisses(before: 10, after: 10), "same newest id: nothing arrived")
        XCTAssertFalse(dismisses(after: nil), "no items at all")
    }
}

/// The list's follow rule when a new item reaches the top of `reversedChatItems`. Sending follows the
/// newest message unconditionally; an arrival follows only when the reader is near the bottom or the
/// empty-draft dismissal just ran - otherwise the reading position wins and the capsule takes over.
final class PopopxChatAutoscrollPolicyTests: XCTestCase {
    func testAMessageSentHereAlwaysFollowsToTheBottom() {
        XCTAssertEqual(
            PopopxChatAutoscrollPolicy.action(newestItemIsSent: true, isNearBottom: false, keyboardJustDismissed: false),
            .scrollToLatest,
            "sending must follow the newest message even while the reader is up in the history"
        )
    }

    func testAnArrivalNearTheBottomFollows() {
        XCTAssertEqual(
            PopopxChatAutoscrollPolicy.action(newestItemIsSent: false, isNearBottom: true, keyboardJustDismissed: false),
            .scrollToLatest
        )
    }

    func testAnArrivalThatJustDismissedTheKeyboardFollows() {
        XCTAssertEqual(
            PopopxChatAutoscrollPolicy.action(newestItemIsSent: false, isNearBottom: false, keyboardJustDismissed: true),
            .scrollToLatest,
            "the empty-draft dismissal cleared the view anyway, so the message must land in sight"
        )
    }

    func testAnArrivalWhileReadingHistoryKeepsThePosition() {
        XCTAssertEqual(
            PopopxChatAutoscrollPolicy.action(newestItemIsSent: false, isNearBottom: false, keyboardJustDismissed: false),
            .keepReading,
            "an overnight backlog must not yank a half-read conversation; the floating capsule is the way back"
        )
    }

    func testTheSentFlagComesFromTheChatDirection() {
        // The policy's `newestItemIsSent` input is `chatDir.sent`; pin the mapping it relies on.
        XCTAssertTrue(CIDirection.directSnd.sent)
        XCTAssertTrue(CIDirection.groupSnd.sent)
        XCTAssertTrue(CIDirection.localSnd.sent)
        XCTAssertFalse(CIDirection.directRcv.sent)
        XCTAssertFalse(CIDirection.channelRcv.sent)
    }
}

/// Bug 3's clock: a camera-class pause is not charged against the burn timer. Both the manager and this
/// type work in monotonic `systemUptime` seconds, so the arithmetic is plain addition.
final class PopopxPauseClockTests: XCTestCase {
    func testTheMaskedTimeIsAddedBack() {
        XCTAssertEqual(PopopxPauseClock.deadlineAfterResuming(1_000, pausedAt: 100, resumedAt: 160), 1_060)
    }

    func testResumingAtThePauseInstantChangesNothing() {
        XCTAssertEqual(PopopxPauseClock.deadlineAfterResuming(1_000, pausedAt: 100, resumedAt: 100), 1_000)
    }

    func testAnOutOfOrderResumeNeverShortensTheMessage() {
        // A resumed timestamp earlier than the paused one can only come from bad input; shortening the
        // window there would hand a free read to exactly the path that is supposed to be careful.
        XCTAssertEqual(PopopxPauseClock.deadlineAfterResuming(1_000, pausedAt: 100, resumedAt: 40), 1_000)
    }

    func testTheRemainingTimeIsTheSameOnBothSidesOfThePause() {
        let deadline = 1_000.0
        let pausedAt = 400.0
        let resumedAt = 655.0
        let remainingBefore = deadline - pausedAt
        let after = PopopxPauseClock.deadlineAfterResuming(deadline, pausedAt: pausedAt, resumedAt: resumedAt)
        XCTAssertEqual(after - resumedAt, remainingBefore, accuracy: 1e-9,
                       "pausing for 255 s must add exactly 255 s, so the viewer loses none of the chosen duration")
    }
}

/// Bug 5's routing table: what the armed top-secret tier does with each draft shape. It is read by both the
/// "+" panel arming cell and the send key, so this is the one place "a photo can be armed" and "an invite
/// link cannot" are defined; the old shared `attachmentDisabled` guard is what refused every photo draft.
final class PopopxSecureRouteTests: XCTestCase {
    private func photo(_ color: UIColor = .systemTeal) -> UIImage {
        UIGraphicsImageRenderer(size: CGSize(width: 4, height: 3)).image { context in
            color.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 4, height: 3))
        }
    }

    private func photoPreview(_ name: String = "photo.jpg", _ content: UploadContent? = nil) -> ComposePreview {
        .mediaPreviews(mediaPreviews: [(name, content ?? .simpleImage(image: photo()))])
    }

    private func route(_ preview: ComposePreview, armed: Int? = PopopxSecureCopy.defaultTTLSeconds,
                       flags: PopopxSecureRoute.Flags = PopopxSecureRoute.Flags()) -> PopopxSecureRoute {
        PopopxSecureRoute.route(preview: preview, secureTTL: armed, flags: flags)
    }

    func testAnUnarmedComposerRefusesBeforeItLooksAtTheDraft() {
        // Precedence is pinned: "not armed" must win over "not plain text", or the user would be told the
        // wrong thing about a draft they never armed.
        let previews: [ComposePreview] = [
            .noPreview,
            photoPreview(),
            .voicePreview(recordingFileName: "voice.m4a", duration: 4),
        ]
        for preview in previews {
            XCTAssertEqual(route(preview, armed: nil), .refused(.notArmed))
        }
    }

    func testPlainTextStaysOnTheTextTier() {
        XCTAssertEqual(route(.noPreview), .secureText)
        XCTAssertEqual(route(.linkPreview(linkPreview: nil)), .secureText,
                       "a link preview is part of the text body, still one sealed line")
        XCTAssertEqual(route(.mediaPreviews(mediaPreviews: [])), .secureText,
                       "an empty media list is an empty draft, not a refusal")
    }

    func testAPhotoDraftTakesTheImageTier() {
        // Bug 5: this line failed under the old guard (every attachment was "already has an attachment").
        XCTAssertEqual(route(photoPreview()), .secureImage)
        XCTAssertEqual(route(.mediaPreviews(mediaPreviews: [
            ("b.png", .imageFile(image: photo(), url: URL(fileURLWithPath: "/tmp/b.png"))),
        ])), .secureImage)
        XCTAssertEqual(route(.mediaPreviews(mediaPreviews: [
            ("c.gif", .animatedImage(image: photo())),
        ])), .secureImage)
        XCTAssertEqual(route(.mediaPreviews(mediaPreviews: [
            ("a.jpg", .simpleImage(image: photo())),
            ("b.jpg", .simpleImage(image: photo())),
        ])), .secureImage, "several photos are still one photo story")
    }

    func testASecurePhotoWithTheBurnTierCarriesTheShorterPromise() {
        // The reported combination: top secret and burn-after-reading armed on one photo draft. The table must
        // keep taking the photo branch (the tiers are independent and the combination is legitimate - the old
        // defect was not a refusal here but the send body dropping the burn duration), and the single SMP TTL
        // that goes on the wire must never outlive either promise.
        XCTAssertEqual(route(photoPreview()), .secureImage,
                       "with both tiers armed the photo draft must still route to the image tier")
        XCTAssertEqual(PopopxSecureRoute.imageTTLSeconds(smpTTL: 30, secureTTL: 60), 30,
                       "burn 30s + secure 60s: the old body sent the 60s dwell and dropped the chosen 30s burn")
        XCTAssertEqual(PopopxSecureRoute.imageTTLSeconds(smpTTL: 300, secureTTL: 15), 15,
                       "burn 300s + secure 15s: the photo must not outlive the stricter secure promise")
        XCTAssertEqual(PopopxSecureRoute.imageTTLSeconds(smpTTL: nil, secureTTL: 60), 60,
                       "secure only: the dwell is the photo's burn timer, unchanged")
        XCTAssertEqual(PopopxSecureRoute.imageTTLSeconds(smpTTL: 45, secureTTL: 45), 45)
    }

    func testARewritingDraftIsRefusedEvenWhenItsShapeWouldOtherwiseFit() {
        let cases: [(String, PopopxSecureRoute.Flags)] = [
            ("editing", PopopxSecureRoute.Flags(isEditing: true)),
            ("forwarding", PopopxSecureRoute.Flags(isForwarding: true)),
            ("live", PopopxSecureRoute.Flags(isLive: true)),
            ("sending", PopopxSecureRoute.Flags(isSending: true)),
            ("reporting", PopopxSecureRoute.Flags(isReporting: true)),
        ]
        for (name, flags) in cases {
            XCTAssertTrue(flags.isRewriting, "\(name) must count as rewriting")
            XCTAssertEqual(route(.noPreview, flags: flags), .refused(.draftInProgress))
            XCTAssertEqual(route(photoPreview(), flags: flags), .refused(.draftInProgress),
                           "the rewriting refusal outranks the photo story")
        }
        XCTAssertFalse(PopopxSecureRoute.Flags().isRewriting)
    }

    func testAnArmedSendIsNotRefusedByItsOwnInProgressClaim() {
        // The regression this pins: `popopxComposerSend` claims `composeState.inProgress` synchronously
        // (the double-tap guard) and only then awaits `popopxSendSecure`, whose re-read of the table saw
        // `isSending` and refused every top-secret text send as `.draftInProgress` - arm, send, alert.
        let claimed = PopopxSecureRoute.Flags(isSending: true)
        XCTAssertEqual(route(.noPreview, flags: claimed), .refused(.draftInProgress),
                       "a draft another send is holding must still be refused")
        XCTAssertEqual(route(.noPreview, flags: claimed.ignoringOwnSendClaim(true)), .secureText,
                       "the claim this send took itself must not read back as a competing draft")
        XCTAssertEqual(route(.linkPreview(linkPreview: nil), flags: claimed.ignoringOwnSendClaim(true)), .secureText,
                       "a text draft with a link preview is still one sealed line after the claim")
    }

    func testTheOwnSendClaimExemptionDropsOnlyTheSendingBit() {
        let released = PopopxSecureRoute.Flags(isSending: true).ignoringOwnSendClaim(true)
        XCTAssertFalse(released.isSending)
        XCTAssertEqual(released, PopopxSecureRoute.Flags(),
                       "the exemption may not leave any other draft state behind")
        let stillRefused: [(String, PopopxSecureRoute.Flags)] = [
            ("editing", PopopxSecureRoute.Flags(isEditing: true, isSending: true)),
            ("forwarding", PopopxSecureRoute.Flags(isForwarding: true, isSending: true)),
            ("live", PopopxSecureRoute.Flags(isLive: true, isSending: true)),
            ("reporting", PopopxSecureRoute.Flags(isSending: true, isReporting: true)),
        ]
        for (name, flags) in stillRefused {
            XCTAssertEqual(route(.noPreview, flags: flags.ignoringOwnSendClaim(true)), .refused(.draftInProgress),
                           "\(name) must stay refused even when the send claim is the caller's own")
        }
        XCTAssertEqual(route(.noPreview, flags: PopopxSecureRoute.Flags(isSending: true).ignoringOwnSendClaim(false)),
                       .refused(.draftInProgress),
                       "without the own-claim marker the concurrent-send refusal is unchanged")
        XCTAssertEqual(route(photoPreview(), flags: PopopxSecureRoute.Flags(isSending: true).ignoringOwnSendClaim(true)),
                       .secureImage,
                       "the exemption must not change what shape an armed photo draft takes")
    }

    func testWhatTheTierCannotCarryIsRefusedByKind() {
        XCTAssertEqual(route(.mediaPreviews(mediaPreviews: [
            ("v.mov", .video(image: photo(), url: URL(fileURLWithPath: "/tmp/v.mov"), duration: 3)),
        ])), .refused(.notPlainText))
        XCTAssertEqual(route(.mediaPreviews(mediaPreviews: [("pending", nil)])), .refused(.notPlainText),
                       "a preview still being prepared cannot be promised a photo story")
        XCTAssertEqual(route(.voicePreview(recordingFileName: "voice.m4a", duration: 4)), .refused(.notPlainText))
        XCTAssertEqual(route(.filePreview(fileName: "notes.pdf", file: URL(fileURLWithPath: "/tmp/notes.pdf"))), .refused(.notPlainText))
        XCTAssertEqual(route(.chatLinkPreview(
            chatLink: MsgChatLink.contact(
                connLink: "smp://example",
                profile: Profile(displayName: "Peer", fullName: ""),
                business: false
            ),
            ownerSig: nil
        )), .refused(.notPlainText), "an invite link goes out as its own message; sealing it as text would break the invite")
    }

    func testTheDraftInProgressSentenceNoLongerBlamesTheAttachment() {
        // The English source is the localisation key; this containment check is only meaningful in English,
        // which is the language the test host runs in. The false clause was "or already has an attachment".
        let draft = PopopxSecureRouteRefusal.draftInProgress.message
        XCTAssertFalse(draft.isEmpty)
        XCTAssertFalse(draft.localizedCaseInsensitiveContains("already has an attachment"),
                       "the old sentence refused a photo draft for 'already has an attachment' - that false clause is exactly bug 5")
        XCTAssertFalse(PopopxSecureRouteRefusal.notPlainText.message.isEmpty)
        XCTAssertFalse(PopopxSecureRouteRefusal.notArmed.message.isEmpty)
    }

    func testThePhotoNoteSaysBiometricsAreNotAskedFor() {
        // The honest boundary of the ruling: photos are encrypted attachments with a burn timer; the
        // biometric gate belongs to the text window only. Promising otherwise would be the one dishonest line.
        XCTAssertFalse(PopopxSecureCopy.imageNote.isEmpty)
        XCTAssertTrue(PopopxSecureCopy.imageNote.localizedCaseInsensitiveContains("biometric"),
                      "the photo note must state that opening a photo does not require biometrics")
        XCTAssertTrue(PopopxSecureCopy.imageNote.localizedCaseInsensitiveContains("encrypted"))
    }

    func testIsImageMatchesExactlyTheThreePhotoShapes() {
        XCTAssertTrue(PopopxSecureRoute.isImage(.simpleImage(image: photo())))
        XCTAssertTrue(PopopxSecureRoute.isImage(.imageFile(image: photo(), url: URL(fileURLWithPath: "/tmp/b.png"))))
        XCTAssertTrue(PopopxSecureRoute.isImage(.animatedImage(image: photo())))
        XCTAssertFalse(PopopxSecureRoute.isImage(.video(image: photo(), url: URL(fileURLWithPath: "/tmp/v.mov"), duration: 1)))
        XCTAssertFalse(PopopxSecureRoute.isImage(nil))
    }
}

/// The async action gate behind every network button: one tap at a time, and every exit
/// path (return, thrown error, 15 s fallback) releases the lock. These assert the two
/// boundary behaviours the double-tap defects came from, not the button's pixels.
final class PopopxAsyncActionGateTests: XCTestCase {
    func testConcurrentTapsOnlyTheFirstTakesTheLock() {
        let gate = PopopxAsyncActionGate()
        let first = gate.begin()
        XCTAssertNotNil(first, "the first tap owns the lock")
        XCTAssertNil(gate.begin(), "a second tap while the first request is in flight must do nothing")
        XCTAssertTrue(gate.isRunning)
        gate.finish(first!)
        XCTAssertFalse(gate.isRunning)
        XCTAssertNotNil(gate.begin(), "the button must be tappable again after the response")
    }

    func testAThrownActionReleasesTheLock() async {
        struct Boom: Error {}
        let gate = PopopxAsyncActionGate()
        var runs = 0
        await gate.run {
            runs += 1
            throw Boom()
        }
        XCTAssertEqual(runs, 1)
        XCTAssertFalse(gate.isRunning, "a thrown error must not strand the button")
        await gate.run { runs += 1 }
        XCTAssertEqual(runs, 2, "the next tap after a failure must still run")
    }

    func testAStalledActionIsReleasedByTheTimeout() async {
        let gate = PopopxAsyncActionGate(timeout: .milliseconds(50))
        let started = Date()
        await gate.run {
            try await Task.sleep(for: .seconds(5))
        }
        XCTAssertFalse(gate.isRunning, "the 15 s fallback (shortened here) must unlock the button")
        XCTAssertLessThan(Date().timeIntervalSince(started), 2)
    }

    func testASecondRunWhileTheFirstIsSuspendedExecutesNothing() async {
        let gate = PopopxAsyncActionGate()
        var runs = 0
        let started = expectation(description: "first run started")
        let (stream, streamContinuation) = AsyncStream<Void>.makeStream()
        let first = Task { @MainActor in
            await gate.run {
                runs += 1
                started.fulfill()
                for await _ in stream { break }
            }
        }
        await fulfillment(of: [started], timeout: 2)
        XCTAssertTrue(gate.isRunning)
        await gate.run { runs += 1 }
        XCTAssertEqual(runs, 1, "the concurrent tap must not execute the action a second time")
        streamContinuation.finish()
        _ = await first.value
        XCTAssertFalse(gate.isRunning)
    }
}

/// The badge exchange page spends only after an explicit confirmation: the main button merely records the
/// tier, Cancel moves nothing, and Confirm executes exactly once. These pin the `PopopxExplicitConfirmation`
/// transitions and the sentence the dialog shows (amount + badge name + days).
final class PopopxBadgeExchangeConfirmationTests: XCTestCase {
    func testRequestOnlyRecordsTheTier() {
        var confirmation = PopopxExplicitConfirmation<PopopxNodeBadgePeriod>()
        var debits: [PopopxNodeBadgePeriod] = []
        confirmation.request(.monthly)
        XCTAssertEqual(confirmation.pending, .monthly)
        XCTAssertTrue(confirmation.isPresented)
        XCTAssertEqual(confirmation.executedCount, 0)
        XCTAssertTrue(debits.isEmpty, "opening the dialog must not touch the debit path")
    }

    func testCancelLeavesTheBalanceAlone() {
        var confirmation = PopopxExplicitConfirmation<PopopxNodeBadgePeriod>()
        var debits = 0
        confirmation.request(.annual)
        confirmation.cancel()
        XCTAssertNil(confirmation.pending)
        XCTAssertFalse(confirmation.isPresented)
        XCTAssertFalse(confirmation.confirm { _ in debits += 1 })
        XCTAssertEqual(debits, 0, "a cancelled request must never execute later")
    }

    func testConfirmExecutesTheChosenTierExactlyOnce() {
        var confirmation = PopopxExplicitConfirmation<PopopxNodeBadgePeriod>()
        var debits: [PopopxNodeBadgePeriod] = []
        confirmation.request(.annual)
        XCTAssertTrue(confirmation.confirm { debits.append($0) })
        XCTAssertEqual(debits, [.annual])
        XCTAssertNil(confirmation.pending)
        XCTAssertFalse(confirmation.confirm { debits.append($0) })
        XCTAssertEqual(debits.count, 1, "a second confirm without a new request must not debit again")
        XCTAssertEqual(confirmation.executedCount, 1)
    }

    func testANewRequestReplacesAnUnansweredTier() {
        var confirmation = PopopxExplicitConfirmation<PopopxNodeBadgePeriod>()
        confirmation.request(.monthly)
        confirmation.request(.annual)
        XCTAssertEqual(confirmation.pending, .annual)
        XCTAssertEqual(confirmation.executedCount, 0)
    }

    func testConsentMessageNamesTheAmountTheBadgeAndTheDays() {
        for period in PopopxNodeBadgePeriod.allCases {
            let message = PopopxBadgeExchangeConsent.message(period: period)
            XCTAssertTrue(message.contains("\(period.creditsCost)"), "amount missing for \(period)")
            XCTAssertTrue(message.contains(PopopxCommerceCopy.badgeProductName), "badge name missing for \(period)")
            XCTAssertTrue(message.contains("\(period.days)"), "day count missing for \(period)")
        }
    }
}

/// The one-shot latch shared by the scan sheets: the capture session keeps delivering frames until
/// the sheet is gone, so only the first accepted scan may navigate and every later frame is dropped.
final class PopopxScanLatchTests: XCTestCase {
    func testTheFirstScanTakesTheLatchAndEveryLaterFrameIsDropped() {
        var latch = PopopxScanLatch()
        XCTAssertFalse(latch.isSpent)
        XCTAssertTrue(latch.take(), "the first accepted scan must win")
        XCTAssertTrue(latch.isSpent)
        XCTAssertFalse(latch.take(), "a frame arriving while the sheet dismisses must be ignored")
        XCTAssertFalse(latch.take())
        XCTAssertTrue(latch.isSpent, "refused frames must not re-arm the latch")
    }
}

/// The redeem panel's stage cell: only `.busy` greys the submit button, and every other cell —
/// a finished result included — leaves the field submittable again, so "nothing happens" is
/// never a reachable tap.
final class PopopxRedeemStageTests: XCTestCase {
    func testOnlyTheBusyStageBlocksSubmission() {
        XCTAssertFalse(PopopxRedeemStage.busy.canSubmit)
    }

    func testEveryOtherStageKeepsTheFieldSubmittable() {
        XCTAssertTrue(PopopxRedeemStage.idle.canSubmit)
        XCTAssertTrue(PopopxRedeemStage.initiated(.initiated).canSubmit)
        XCTAssertTrue(PopopxRedeemStage.initiated(.failed(.codeMalformed)).canSubmit,
                      "a refusal must let the user correct the code and try again")
        XCTAssertTrue(PopopxRedeemStage.localNote("nothing pasted yet").canSubmit)
    }
}

/// The create-group flow finishes from a page that was *pushed* onto the Contacts tab's stack and hands the
/// user over to the new conversation in the Chats tab. `dismissAllSheets` only dismisses sheets, so the stack
/// reset (`PopopxContactsNavTrack.reset()`) is what keeps a later switch back to Contacts landing on the
/// address book instead of the finished create-group page. These pin that reset seam.
@MainActor
final class PopopxContactsNavTrackTests: XCTestCase {
    func testResetPopsTheWholeCreateGroupStack() {
        let track = PopopxContactsNavTrack()
        track.path.append("groups")
        track.path.append("createGroup")
        XCTAssertEqual(track.path.count, 2)

        track.reset()

        XCTAssertTrue(track.path.isEmpty, "the create-group page and the groups page must both be popped")
    }

    func testResetOnAnAlreadyCleanStackIsANoOpAndTheTrackStaysUsable() {
        let track = PopopxContactsNavTrack()
        track.reset()
        XCTAssertEqual(track.path.count, 0)

        track.path.append("groups")
        XCTAssertEqual(track.path.count, 1, "a reset must not leave the path in an unpushable state")
    }
}

// MARK: - Lists bar create entry

/// Pins the restored create entry of the Messages filter bar (`PopopxChatFilterBar`).
///
/// The 2026-12-01 regression: the redesigned page had kept list creation only inside a chat's swipe panel,
/// so the Lists bar itself offered no way to create a list. This contract is checkable in-process: the bar
/// with `onCreateList` wired must draw the trailing `+` capsule, the bar with it nil must not, and neither
/// variant may leave the single-capsule height at 375pt (the row scrolls, it never wraps).
///
/// The tap-through half of the regression - tap `+`, name the list, save, the list appears on the bar and
/// filters - needs a live app, so it lives in `Tests iOS` (`PopopxListsCreateRegressionTests`).
@MainActor
final class PopopxChatListsBarTests: XCTestCase {
    func testListsCreateEntryRenders() throws {
        CurrentColors = snapshotTheme(false)
        // The bar is a horizontal `ScrollView`, so `sizeThatFits` only echoes whatever height it is
        // offered - the row's real height is read off the render instead: the vertical extent of
        // non-background ink (one capsule row ~52pt; a wrapped second line would be ~104pt).
        let plain = try renderBar(createWired: false, width: 800)
        let wired = try renderBar(createWired: true, width: 800)
        let diff = try XCTUnwrap(differingPixels(plain, wired))
        XCTAssertGreaterThan(diff, 120,
                             "a wired bar must draw the trailing + capsule (diff was \(diff) px)")
        let height = try XCTUnwrap(inkExtent(of: wired))
        XCTAssertGreaterThan(height, 40, "the filter row must actually draw")
        XCTAssertLessThanOrEqual(height, 60,
                                 "the filter bar must stay one capsule row high (drew \(height)pt)")
        // Narrow phone: the entry sits at the end of the row's horizontal scroll, so at scroll
        // position 0 it starts beyond the right edge (by design - the row scrolls, it never wraps).
        // What must hold at 375pt is that the row still renders one capsule high.
        let narrowPlain = try renderBar(createWired: false, width: 375)
        let narrowWired = try renderBar(createWired: true, width: 375)
        XCTAssertEqual(try XCTUnwrap(inkExtent(of: narrowPlain)), height, accuracy: 0.5,
                       "narrow width must not change the row height for the plain bar")
        let narrowHeight = try XCTUnwrap(inkExtent(of: narrowWired))
        XCTAssertEqual(narrowHeight, height, accuracy: 0.5,
                       "narrow width must not change the row height (drew \(narrowHeight)pt)")
        // The QA device width (iPhone 15 Pro, 393pt): the row is a horizontal `ScrollView`, so the
        // overflow must be absorbed by scrolling, never by wrapping or by widening the parent.
        // (At scroll position 0 the create capsule can sit past the right edge - the wired render
        // then matches the plain one; the height is what proves containment.)
        let phonePlain = try renderBar(createWired: false, width: 393)
        let phoneWired = try renderBar(createWired: true, width: 393)
        let phoneHeight = try XCTUnwrap(inkExtent(of: phoneWired))
        XCTAssertEqual(phoneHeight, height, accuracy: 0.5,
                       "393pt must keep the filter bar one capsule row high (drew \(phoneHeight)pt)")
        XCTAssertEqual(try XCTUnwrap(inkExtent(of: phonePlain)), height, accuracy: 0.5,
                       "393pt must keep the plain bar one capsule row high")
    }

    private func renderBar(createWired: Bool, width: CGFloat) throws -> UIImage {
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let bar = PopopxChatFilterBar(
            selection: .constant(.all),
            counts: [:],
            lists: [PopopxListOption(filter: nil, title: "All", emoji: nil, count: 0)],
            listSelection: nil,
            onSelectList: { _ in },
            onCreateList: createWired ? {} : nil
        )
        let host = UIHostingController(rootView: bar)
        let window = UIWindow(windowScene: windowScene)
        window.overrideUserInterfaceStyle = .light
        window.backgroundColor = .white
        window.rootViewController = host
        window.frame = CGRect(x: 0, y: 0, width: width, height: 200)
        window.isHidden = false
        settle()
        defer {
            window.isHidden = true
            window.rootViewController = nil
        }
        return windowImage(window)
    }

    /// The vertical extent, in points, of everything that is not the white window background.
    private func inkExtent(of image: UIImage) -> CGFloat? {
        guard let (data, width, height) = rgbaPixels(image) else { return nil }
        var first = -1
        var last = -1
        for y in 0..<height {
            let row = y * width * 4
            for x in 0..<width {
                let i = row + x * 4
                if data[i] < 240 || data[i + 1] < 240 || data[i + 2] < 240 {
                    if first < 0 { first = y }
                    last = y
                    break
                }
            }
        }
        guard first >= 0 else { return nil }
        return CGFloat(last - first + 1) / image.scale
    }

    private func differingPixels(_ lhs: UIImage, _ rhs: UIImage) -> Int? {
        guard let (lp, lw, lh) = rgbaPixels(lhs), let (rp, rw, rh) = rgbaPixels(rhs),
              lw == rw, lh == rh else { return nil }
        var count = 0
        for i in stride(from: 0, to: lp.count, by: 4) where
            lp[i] != rp[i] || lp[i + 1] != rp[i + 1] || lp[i + 2] != rp[i + 2] {
            count += 1
        }
        return count
    }

    private func rgbaPixels(_ image: UIImage) -> (data: [UInt8], width: Int, height: Int)? {
        guard let cg = image.cgImage else { return nil }
        var data = [UInt8](repeating: 0, count: cg.width * cg.height * 4)
        let ok = data.withUnsafeMutableBytes { buffer -> Bool in
            guard let ctx = CGContext(
                data: buffer.baseAddress, width: cg.width, height: cg.height,
                bitsPerComponent: 8, bytesPerRow: cg.width * 4,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else { return false }
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
            return true
        }
        return ok ? (data, cg.width, cg.height) : nil
    }
}

// "Only delete conversation" leaves the contact with `chatDeleted = true`; only "Delete contact"
// removes it whole. Both entries that surface the archive — the Messages `+` menu row and the
// Contacts page row — gate on `ChatModel.hasArchivedContacts`, so a regression there makes a
// "conversation-only" deletion unrecoverable. These legs pin the predicate and both transitions.
final class PopopxArchivedContactsTests: XCTestCase {
    private func chat(_ contact: Contact) -> Chat {
        Chat(chatInfo: .direct(contact: contact))
    }

    private func contact(chatDeleted: Bool, id: Int64 = 1) -> Contact {
        var contact = Contact.sampleData
        contact.contactId = id
        contact.chatDeleted = chatDeleted
        return contact
    }

    func testAnEmptyListHasNoArchiveEntry() {
        XCTAssertFalse(ChatModel().hasArchivedContacts)
    }

    func testOnlyDeleteConversationOpensTheArchiveEntry() {
        let model = ChatModel()
        model.replaceChat("@1", chat(contact(chatDeleted: true)))
        XCTAssertTrue(model.hasArchivedContacts)
    }

    func testMessagingAgainClosesTheArchiveEntry() {
        let model = ChatModel()
        model.replaceChat("@1", chat(contact(chatDeleted: true)))
        XCTAssertTrue(model.hasArchivedContacts)
        // Sending a message auto-un-archives by writing `chatDeleted = false` back into the list.
        model.replaceChat("@1", chat(contact(chatDeleted: false)))
        XCTAssertFalse(model.hasArchivedContacts)
    }

    func testOrdinaryContactsGroupsAndNotesAreNotArchived() {
        let model = ChatModel()
        model.replaceChat("@1", chat(contact(chatDeleted: false)))
        model.replaceChat("group", Chat(chatInfo: .group(groupInfo: .sampleData, groupChatScope: nil)))
        model.replaceChat("local", Chat(chatInfo: .local(noteFolder: .sampleData)))
        XCTAssertFalse(model.hasArchivedContacts)
    }
}

// The POPOPX Lock toggle may only reach the group default the share extension reads
// (`ShareModel`) after local authentication succeeds. A cancelled or failed Face ID / passcode
// check rolls the switch back; the stored value must still be the pre-toggle one, or the
// extension would gate on a lock the app itself refused to confirm.
final class PopopxLockPersistenceTests: XCTestCase {
    private var original: Any?

    override func setUp() {
        super.setUp()
        original = groupDefaults.object(forKey: GROUP_DEFAULT_APP_LOCAL_AUTH_ENABLED)
    }

    override func tearDown() {
        if let original {
            groupDefaults.set(original, forKey: GROUP_DEFAULT_APP_LOCAL_AUTH_ENABLED)
        } else {
            groupDefaults.removeObject(forKey: GROUP_DEFAULT_APP_LOCAL_AUTH_ENABLED)
        }
        super.tearDown()
    }

    func testAnUnauthenticatedChangeNeverWritesTheGroupDefault() {
        appLocalAuthEnabledGroupDefault.set(false)
        PopopxLockPersistence.lockDidChange(enabled: true, authenticated: false)
        XCTAssertFalse(appLocalAuthEnabledGroupDefault.get(),
                       "a cancelled Face ID check must not enable the lock")
    }

    func testARollbackLeavesTheStoredValueUntouched() {
        appLocalAuthEnabledGroupDefault.set(true)
        PopopxLockPersistence.lockDidChange(enabled: false, authenticated: false)
        XCTAssertTrue(appLocalAuthEnabledGroupDefault.get(),
                      "a refused disable must leave the lock enabled")
    }

    func testAnAuthenticatedChangeWritesBothDirections() {
        appLocalAuthEnabledGroupDefault.set(true)
        PopopxLockPersistence.lockDidChange(enabled: false, authenticated: true)
        XCTAssertFalse(appLocalAuthEnabledGroupDefault.get())
        PopopxLockPersistence.lockDidChange(enabled: true, authenticated: true)
        XCTAssertTrue(appLocalAuthEnabledGroupDefault.get())
    }
}

// The English plural bugs from the QA report: "1 minutes / 1 hours / 1 posts / 1 cycles".
// The formatter must select the dedicated singular entries; asserting against the resolved
// translations keeps these legs valid on every test-host language.
final class PopopxSecureDurationTests: XCTestCase {
    func testOneMinuteAndOneHourUseTheSingularArms() {
        XCTAssertEqual(PopopxSecureCopy.duration(60), NSLocalizedString("1 minute", comment: ""))
        XCTAssertEqual(PopopxSecureCopy.duration(3_600), NSLocalizedString("1 hour", comment: ""))
        XCTAssertNotEqual(PopopxSecureCopy.duration(3_600),
                          String(format: NSLocalizedString("%lld hours", comment: ""), 1),
                          "the old \"1 hours\" bug must stay gone")
    }

    func testLongerDurationsKeepThePluralArms() {
        XCTAssertEqual(PopopxSecureCopy.duration(120),
                       String(format: NSLocalizedString("%lld minutes", comment: ""), 2))
        XCTAssertEqual(PopopxSecureCopy.duration(7_200),
                       String(format: NSLocalizedString("%lld hours", comment: ""), 2))
    }
}

// The internal configuration channel's identity, and the one gate every user-facing list and counter
// asks before showing a conversation.
//
// Before this round the hiding was typed refs alone, and a ref is written only after a successful
// silencing join: a failed settings write, a `.known`/`.ownLink` plan path, or a rebuilt profile left
// the channel visible and counting. These legs are the first evidence that a conversation *named*
// like the channel is hidden with no stored ref at all — the state those paths leave behind.
final class PopopxSystemConfigChannelTests: XCTestCase {
    // MARK: - ① The channel never reaches a user-facing surface

    private func channelContact(alias: String = "") -> ChatInfo {
        var contact = Contact.sampleData
        contact.profile.displayName = PopopxSystemConfigChannel.displayName
        contact.profile.fullName = PopopxSystemConfigChannel.displayName
        contact.profile.localAlias = alias
        return .direct(contact: contact)
    }

    private func channelGroup(alias: String = "") -> ChatInfo {
        var groupInfo = GroupInfo.sampleData
        groupInfo.groupProfile.displayName = PopopxSystemConfigChannel.displayName
        groupInfo.groupProfile.fullName = PopopxSystemConfigChannel.displayName
        groupInfo.localAlias = alias
        return .group(groupInfo: groupInfo, groupChatScope: nil)
    }

    private func plainContact() -> ChatInfo {
        var contact = Contact.sampleData
        contact.profile.displayName = "Alice"
        contact.profile.fullName = "Alice"
        return .direct(contact: contact)
    }

    private func plainGroup() -> ChatInfo {
        var groupInfo = GroupInfo.sampleData
        groupInfo.groupProfile.displayName = "Team"
        groupInfo.groupProfile.fullName = "Team"
        return .group(groupInfo: groupInfo, groupChatScope: nil)
    }

    func testTheChannelNameMarkerRecognizesTheDeployedSpellings() {
        XCTAssertTrue(PopopxSystemConfigChannel.matches(name: "popopx-sys-cfg"))
        XCTAssertTrue(PopopxSystemConfigChannel.matches(name: "POPOPX-SYS-CFG"))
        XCTAssertTrue(PopopxSystemConfigChannel.matches(name: "POPOPX System Config"))
        XCTAssertTrue(PopopxSystemConfigChannel.matches(name: "  POPOPX System Config\n"))
        XCTAssertTrue(PopopxSystemConfigChannel.matches(name: "popopx-sys-cfg · announcements"))
        // Controls: names that are only near the deployed ones must not be swept in.
        XCTAssertFalse(PopopxSystemConfigChannel.matches(name: "Alice"))
        XCTAssertFalse(PopopxSystemConfigChannel.matches(name: "System Config"))
        XCTAssertFalse(PopopxSystemConfigChannel.matches(name: "POPOPX System Config 2"))
        XCTAssertFalse(PopopxSystemConfigChannel.matches(name: ""))
    }

    func testTheChannelIsHiddenInEveryConversationShapeWithoutAnyStoredRef() {
        // The ref list is empty on purpose: this is the state a failed settings write leaves, and the
        // case the typed-ref check alone could not hide. All four surfaces — Messages list, Lists
        // filters, search results, Contacts lists — and both unread counters (tab badge and app icon)
        // ask this one gate, so each shape below stands for all of them.
        let none: Set<PopopxSystemChatRef> = []
        XCTAssertTrue(PopopxSystemChatFilter.hides(channelContact(), refs: none))
        XCTAssertTrue(PopopxSystemChatFilter.hides(channelGroup(), refs: none))
        // A local alias renames what the row shows; the profile name underneath is the witness.
        XCTAssertTrue(PopopxSystemChatFilter.hides(channelContact(alias: "cfg"), refs: none))
        XCTAssertTrue(PopopxSystemChatFilter.hides(channelGroup(alias: "cfg"), refs: none))
        // The identifier spelling, which the operator also deploys.
        var byIdentifier = Contact.sampleData
        byIdentifier.profile.displayName = "popopx-sys-cfg"
        byIdentifier.profile.fullName = "popopx-sys-cfg"
        XCTAssertTrue(PopopxSystemChatFilter.hides(.direct(contact: byIdentifier), refs: none))
    }

    func testTheGateLeavesOrdinaryConversationsAlone() {
        let none: Set<PopopxSystemChatRef> = []
        XCTAssertFalse(PopopxSystemChatFilter.hides(plainContact(), refs: none))
        XCTAssertFalse(PopopxSystemChatFilter.hides(plainGroup(), refs: none))
        XCTAssertFalse(PopopxSystemChatFilter.hides(.local(noteFolder: NoteFolder.sampleData), refs: none))
        // A user's own "System Config" group stays: only the exact deployed display name matches.
        var ownGroup = GroupInfo.sampleData
        ownGroup.groupProfile.displayName = "My System Config"
        ownGroup.groupProfile.fullName = "My System Config"
        XCTAssertFalse(PopopxSystemChatFilter.hides(.group(groupInfo: ownGroup, groupChatScope: nil), refs: none))
    }

    func testAStoredRefHidesOnlyItsOwnChatKind() throws {
        // Contact id 1 and group id 1 collide across the two sequences; a bare id would hide both.
        let contactRef = try XCTUnwrap(PopopxSystemChatRef(chatType: .direct, apiId: 1))
        let groupRef = try XCTUnwrap(PopopxSystemChatRef(chatType: .group, apiId: 1))
        XCTAssertTrue(PopopxSystemChatFilter.hides(plainContact(), refs: [contactRef]))
        XCTAssertFalse(PopopxSystemChatFilter.hides(plainGroup(), refs: [contactRef]))
        XCTAssertTrue(PopopxSystemChatFilter.hides(plainGroup(), refs: [groupRef]))
        XCTAssertFalse(PopopxSystemChatFilter.hides(plainContact(), refs: [groupRef]))
    }

    // MARK: - ② The badge paths answer to the same gate

    func testTheChannelNeverRaisesTheAppBadge() {
        // Hiding a conversation from every list is not the same as keeping it out of the counters: the
        // unread collector reaches `NtfManager.changeNtfBadgeCount` once per delivered line, and a hidden
        // chat whose messages still increment that number surfaces as an app-icon badge nobody can
        // explain. This leg pins the incremental half; `totalUnreadCountForAllUsers` is the recomputed half.
        let model = ChatModel()
        model.currentUser = User.sampleData
        model.replaceChat("@1", Chat(chatInfo: plainContact()))
        model.replaceChat("@2", Chat(chatInfo: channelContact()))
        // `replaceChat` inserts at the head, so index 0 is the channel and index 1 the ordinary chat.
        let before = ntfBadgeCountGroupDefault.get()
        defer { ntfBadgeCountGroupDefault.set(before) }

        model.changeUnreadCounter(0, by: 1, unreadMentions: 0)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "the hidden chat does not even count internally")
        XCTAssertEqual(ntfBadgeCountGroupDefault.get(), before, "no app-icon increment for the hidden channel")

        // Control: the same call for an ordinary conversation is the increment the gate lets through.
        model.changeUnreadCounter(1, by: 1, unreadMentions: 0)
        XCTAssertEqual(model.chats[1].chatStats.unreadCount, 1)
        XCTAssertEqual(ntfBadgeCountGroupDefault.get(), before + 1)
    }

    // MARK: - ② The signed update path still verifies real signatures

    func testAnEphemeralKeySignatureOverTheDomainBoundBodyVerifies() throws {
        // The production private key deliberately lives outside this repository, so the anchor path can
        // only be proven by refusal. The rule `decodeConfigFrame` applies is the same one exercised
        // here with the key list injected: sign `signatureDomain + compressed`, expect the accepting
        // key's index — the value the payload's `kid` is checked against.
        let key = Curve25519.Signing.PrivateKey()
        let compressed = try XCTUnwrap(Data(base64Encoded: Cfg.canonicalDeflate))
        let message = PopopxServerConfigTrust.signatureDomain + compressed
        let signature = try key.signature(for: message)
        XCTAssertEqual(signature.count, PopopxServerConfigLimits.signatureByteCount)

        XCTAssertEqual(PopopxServerConfigTrust.verify(signature: signature, message: message, keys: [key.publicKey]), 0)
        // Second position answers with its own index.
        let other = Curve25519.Signing.PrivateKey()
        XCTAssertEqual(
            PopopxServerConfigTrust.verify(signature: signature, message: message, keys: [other.publicKey, key.publicKey]),
            1
        )

        // A tampered body fails.
        var tampered = message
        tampered[tampered.count - 1] ^= 0xff
        XCTAssertNil(PopopxServerConfigTrust.verify(signature: signature, message: tampered, keys: [key.publicKey]))

        // The domain is part of the signed bytes: the same body without the prefix is a different message.
        XCTAssertNil(PopopxServerConfigTrust.verify(signature: signature, message: compressed, keys: [key.publicKey]))

        // Wrong key.
        XCTAssertNil(PopopxServerConfigTrust.verify(signature: signature, message: message, keys: [other.publicKey]))

        // Wrong length is refused before any key is consulted.
        let short = Data(signature.dropLast())
        XCTAssertNil(PopopxServerConfigTrust.verify(signature: short, message: message, keys: [key.publicKey]))
    }

    func testThePinnedAnchorStillRefusesAnyKeyItDidNotIssue() throws {
        let key = Curve25519.Signing.PrivateKey()
        let compressed = try XCTUnwrap(Data(base64Encoded: Cfg.canonicalDeflate))
        let message = PopopxServerConfigTrust.signatureDomain + compressed
        let signature = try key.signature(for: message)
        XCTAssertNil(PopopxServerConfigTrust.verify(signature: signature, message: message))
        // The seam's empty list verifies nothing — fail-closed, as the anchor path reads a corrupted build.
        XCTAssertNil(PopopxServerConfigTrust.verify(signature: signature, message: message, keys: []))
    }
}

final class PopopxCreationFailoverTests: XCTestCase {
    private enum FakeError: Error { case transient }

    private final class Calls {
        var count = 0
    }

    func testSuccessDoesNotRetry() async {
        let calls = Calls()
        let result: Result<Int, Error> = await PopopxCreationFailover.run(
            attempts: 3,
            backoff: .immediate,
            isRetryable: { _ in true },
            operation: { () async -> Result<Int, Error> in
                calls.count += 1
                return .success(7)
            }
        )
        XCTAssertEqual(calls.count, 1)
        XCTAssertEqual(try? result.get(), 7)
    }

    func testRetryableFailureRetriesUntilSuccess() async {
        let calls = Calls()
        let result: Result<Int, Error> = await PopopxCreationFailover.run(
            attempts: 3,
            backoff: .immediate,
            isRetryable: { _ in true },
            operation: { () async -> Result<Int, Error> in
                calls.count += 1
                return calls.count < 3 ? .failure(FakeError.transient) : .success(calls.count)
            }
        )
        XCTAssertEqual(calls.count, 3)
        XCTAssertEqual(try? result.get(), 3)
    }

    func testEveryAttemptFailingEndsAfterMaximumAttempts() async {
        let calls = Calls()
        let result: Result<Int, Error> = await PopopxCreationFailover.run(
            attempts: PopopxCreationFailover.maximumAttempts,
            backoff: .immediate,
            isRetryable: { _ in true },
            operation: { () async -> Result<Int, Error> in
                calls.count += 1
                return .failure(FakeError.transient)
            }
        )
        XCTAssertEqual(PopopxCreationFailover.maximumAttempts, 3)
        XCTAssertEqual(calls.count, 3)
        if case .success = result { XCTFail("attempts exhausted must return the last failure") }
    }

    func testNonRetryableFailureStopsAtOnce() async {
        let calls = Calls()
        let result: Result<Int, Error> = await PopopxCreationFailover.run(
            attempts: 3,
            backoff: .immediate,
            isRetryable: { _ in false },
            operation: { () async -> Result<Int, Error> in
                calls.count += 1
                return .failure(FakeError.transient)
            }
        )
        XCTAssertEqual(calls.count, 1)
        if case .success = result { XCTFail("a non-retryable error must not be retried") }
    }

    func testSingleAttemptNeverRetries() async {
        let calls = Calls()
        _ = await PopopxCreationFailover.run(
            attempts: 1,
            backoff: .immediate,
            isRetryable: { _ in true },
            operation: { () async -> Result<Int, Error> in
                calls.count += 1
                return .failure(FakeError.transient)
            }
        )
        XCTAssertEqual(calls.count, 1)
    }

    func testFailureMessageIsTheGenericRedactedSentence() {
        XCTAssertEqual(
            PopopxCreationFailover.failureMessage,
            "Unable to create link right now. Please check your network connection and try again."
        )
    }

    func testFailureMessageNamesNoServerDestination() {
        let message = PopopxCreationFailover.failureMessage
        XCTAssertFalse(message.contains("://"))
        XCTAssertFalse(message.lowercased().contains("onion"))
        XCTAssertFalse(message.lowercased().contains("smp"))
        XCTAssertNil(message.range(of: #"\b\d{1,3}(\.\d{1,3}){3}\b"#, options: .regularExpression), "no IPv4 literal")
        XCTAssertNil(message.range(of: #"\b[a-z0-9-]+\.(im|chat|com|net|org|io)\b"#, options: .regularExpression), "no hostname or domain")
        XCTAssertNil(message.range(of: #":\d{2,5}\b"#, options: .regularExpression), "no port")
    }
}

// MARK: - NativeTextEditor reentrancy guard

/// Pins the 2026-12-01 fix for "Modifying state during view update, this will cause undefined
/// behavior" (NativeTextEditor.swift:271): `updateUIView` mutates the UITextView, UIKit fires the
/// `UITextViewDelegate` callbacks synchronously, and the delegate used to write the `selectedRange`
/// and `height` bindings back while SwiftUI was still updating. The seam is the
/// `isUpdatingFromSwiftUI` flag. The first three legs drive the delegate at that boundary directly;
/// the hosted leg pins the user-facing sync (external clear / draft injection / caret injection) so
/// the guard cannot be satisfied by silencing the write-back altogether.
final class PopopxNativeTextEditorReentrancyTests: XCTestCase {

    private final class Recorder<T> {
        var value: T
        var writes: [T] = []
        init(_ value: T) { self.value = value }
        var binding: Binding<T> {
            Binding(get: { self.value }, set: { self.writes.append($0); self.value = $0 })
        }
    }

    private struct Inputs {
        let text = Recorder("hello")
        let height = Recorder<CGFloat>(0)
        let range = Recorder(NSRange(location: 0, length: 0))
        let placeholder = Recorder<String?>(nil)
    }

    private func makeEditor(_ i: Inputs) -> NativeTextEditor {
        NativeTextEditor(
            text: i.text.binding,
            disableEditing: .constant(false),
            height: i.height.binding,
            focused: .constant(false),
            lastUnfocusedDate: .constant(Date()),
            placeholder: i.placeholder.binding,
            selectedRange: i.range.binding,
            onImagesAdded: { _ in }
        )
    }

    /// The same wiring `makeUIView` performs: the field is its own delegate and its parent carries
    /// the bindings.
    private func makeField(_ i: Inputs) -> CustomUITextField {
        let field = CustomUITextField(parent: makeEditor(i), height: i.height.binding)
        field.frame = CGRect(x: 0, y: 0, width: 320, height: NativeTextEditor.minHeight)
        field.delegate = field
        field.updateFont()
        field.text = "hello"
        field.selectedRange = NSRange(location: 5, length: 0)
        i.range.writes.removeAll()
        i.height.writes.removeAll()
        return field
    }

    private func pump() {
        let deadline = Date().addingTimeInterval(0.3)
        while Date() < deadline {
            RunLoop.main.run(until: Date().addingTimeInterval(0.01))
        }
    }

    func testDelegateWriteBackIsSuppressedInsideTheUpdateCycle() {
        let i = Inputs()
        let field = makeField(i)

        field.isUpdatingFromSwiftUI = true
        field.text = "hey"
        field.textViewDidChangeSelection(field)   // what UIKit fires synchronously during updateUIView
        XCTAssertTrue(i.range.writes.isEmpty,
                      "the delegate wrote selectedRange back while SwiftUI was updating: \(i.range.writes)")
        field.isUpdatingFromSwiftUI = false

        i.range.value = NSRange(location: 99, length: 0)
        field.textViewDidChangeSelection(field)
        // The write is deferred out of the delegate call by design (`updateSelectedRange`), so the
        // binding only catches up once the main loop drains.
        pump()
        XCTAssertEqual(i.range.value, field.selectedRange,
                       "outside the update the caret must still sync into the binding")
        XCTAssertEqual(i.range.value, NSRange(location: 3, length: 0),
                       "the sync carries the caret UIKit actually applied, not the stale (99,0)")
    }

    /// The legacy composer's caret sync is deferred out of the delegate call, so a SwiftUI
    /// re-render can run before the binding catches up. `updateUIView`'s caret push used to take
    /// that lagging binding as an instruction and reset the caret to the start after every
    /// keystroke, scrambling typed text (R5G-I1-1 arrived as 1-1I-G5R on device).
    func testStaleBindingDoesNotPullTheCaretBackAfterATypingStep() {
        let i = Inputs()
        let field = makeField(i)   // binding (0,0); caret at the end of "hello"

        field.textViewDidChangeSelection(field)   // UIKit's callback after a keystroke moved the caret
        XCTAssertTrue(i.range.writes.isEmpty, "the write-back must stay queued out of the delegate call")

        // SwiftUI re-renders before the queued write lands: the selectedRange binding still holds
        // the pre-edit (0,0) while the caret has already moved to 5.
        field.applySelectedRangeFromSwiftUI(i.range.value)
        XCTAssertEqual(field.selectedRange, NSRange(location: 5, length: 0),
                       "a lagging binding reset the user's caret to the start of the text")

        pump()
        XCTAssertEqual(i.range.value, NSRange(location: 5, length: 0),
                       "the queued write-back never reached the binding")
    }

    func testHostCaretInjectionStillAppliesWhenNoWriteBackIsQueued() {
        let i = Inputs()
        let field = makeField(i)
        pump()

        field.applySelectedRangeFromSwiftUI(NSRange(location: 2, length: 0))
        XCTAssertEqual(field.selectedRange, NSRange(location: 2, length: 0),
                       "the host's caret injection must still move the caret")

        pump()
        XCTAssertEqual(i.range.value, NSRange(location: 2, length: 0),
                       "after the injection the binding must agree with UIKit")
    }

    func testClampedSelectionReconcilesAfterTheUpdateCycle() {
        let i = Inputs()
        let field = makeField(i)
        i.range.value = NSRange(location: 5, length: 0)

        field.isUpdatingFromSwiftUI = true
        field.text = "abc"
        field.selectedRange = NSRange(location: 3, length: 0)
        field.textViewDidChangeSelection(field)   // the write-back the old code did mid-update
        field.isUpdatingFromSwiftUI = false
        XCTAssertEqual(i.range.value, NSRange(location: 5, length: 0),
                       "the guard must leave the binding untouched during the update")

        field.reconcileSelectionAfterSwiftUIUpdate()
        pump()
        XCTAssertEqual(i.range.value, NSRange(location: 3, length: 0),
                       "after the update the binding must adopt the clamped caret")

        let writes = i.range.writes.count
        field.reconcileSelectionAfterSwiftUIUpdate()
        pump()
        XCTAssertEqual(i.range.writes.count, writes, "no second write when there is no divergence")
    }

    func testHeightWriteIsDeferredInsideTheUpdateCycle() {
        let i = Inputs()
        let field = makeField(i)

        field.isUpdatingFromSwiftUI = true
        field.updateHeight()
        XCTAssertTrue(i.height.writes.isEmpty,
                      "height was written while SwiftUI was updating: \(i.height.writes)")
        field.isUpdatingFromSwiftUI = false

        pump()
        XCTAssertFalse(i.height.writes.isEmpty, "the deferred height never arrived")
        XCTAssertEqual(i.height.value, field.newHeight)
    }

    func testStaleDeferredHeightWriteIsDropped() {
        let i = Inputs()
        let field = makeField(i)

        field.isUpdatingFromSwiftUI = true
        field.updateHeight()   // queues the first height
        field.isUpdatingFromSwiftUI = false
        XCTAssertTrue(i.height.writes.isEmpty)

        field.text = String(repeating: "a longer line of text\n", count: 3)
        field.updateHeight()   // queues a newer height; both writes drain on the next main-loop turn
        XCTAssertTrue(i.height.writes.isEmpty,
                      "a height write landed inside the call that measured it: \(i.height.writes)")
        let fresh = field.newHeight

        pump()   // both queued writes run now; the stale one re-validates against newHeight and drops
        XCTAssertEqual(i.height.writes, [fresh], "only the newest height may reach the binding")
        XCTAssertEqual(i.height.value, fresh, "a queued stale height overwrote the newer one")
        XCTAssertEqual(field.newHeight, fresh)
    }

    @MainActor
    func testHostedEditorFollowsExternalClearAndCaretInjection() throws {
        let windowScene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let state = HostedState()
        let host = UIHostingController(rootView: HostedEditor(state: state))
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = host
        window.frame = CGRect(x: 0, y: 0, width: 402, height: 300)
        window.isHidden = false
        settle()
        defer {
            window.isHidden = true
            window.rootViewController = nil
        }
        let field = try XCTUnwrap(textView(in: host.view))
        XCTAssertEqual(field.text, "draft")
        XCTAssertGreaterThan(state.height, 0, "makeUIView's deferred height never landed")

        state.text = ""   // external clear: updateUIView clamps the caret, the write-back must stay outside the update
        settle()
        XCTAssertEqual(field.text, "")
        XCTAssertEqual(state.selectedRange, field.selectedRange,
                       "after an external clear the binding must carry the clamped caret, not the stale (5,0)")

        state.text = "injected draft"   // draft injection
        settle()
        XCTAssertEqual(field.text, "injected draft")

        state.selectedRange = NSRange(location: 6, length: 2)   // caret injection from the host
        settle()
        XCTAssertEqual(field.selectedRange, NSRange(location: 6, length: 2))
    }

    private final class HostedState: ObservableObject {
        @Published var text = "draft"
        @Published var selectedRange = NSRange(location: 5, length: 0)
        @Published var height: CGFloat = 0
        @Published var focused = false
        @Published var lastUnfocusedDate = Date.distantPast
    }

    private struct HostedEditor: View {
        @ObservedObject var state: HostedState

        var body: some View {
            NativeTextEditor(
                text: $state.text,
                disableEditing: .constant(false),
                height: $state.height,
                focused: $state.focused,
                lastUnfocusedDate: $state.lastUnfocusedDate,
                placeholder: .constant("Message"),
                selectedRange: $state.selectedRange,
                onImagesAdded: { _ in }
            )
        }
    }

    private func textView(in view: UIView) -> UITextView? {
        if let tv = view as? UITextView { return tv }
        for sub in view.subviews {
            if let found = textView(in: sub) { return found }
        }
        return nil
    }
}

// MARK: - Channel creation: fallback deadline, cancel and late answers

/// Pins the P0 repair behind "Creating channel" never ending: the screen owns a generation-based
/// state machine, the fallback deadline ends the loading state on its own, and every answer that
/// arrives after the deadline or after Cancel is rejected instead of navigating a dead screen.
final class PopopxChannelCreationStateTests: XCTestCase {

    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // POPOPX Snapshots
        .deletingLastPathComponent() // ios
        .deletingLastPathComponent() // apps
        .deletingLastPathComponent() // repo root

    func testBeginEntersCreatingWithAFreshGeneration() {
        var state = PopopxChannelCreationState()
        XCTAssertEqual(state.status, .idle)
        let attempt = state.begin()
        XCTAssertEqual(state.status, .creating)
        XCTAssertTrue(state.accepts(attempt))
    }

    func testDeadlineEndsTheLoadingState() {
        var state = PopopxChannelCreationState()
        let attempt = state.begin()
        state.expire(attempt)
        XCTAssertEqual(state.status, .failed, "the fallback must leave the spinner")
    }

    func testAnOlderDeadlineCannotExpireTheCurrentAttempt() {
        var state = PopopxChannelCreationState()
        let first = state.begin()
        _ = state.begin()
        state.expire(first)
        XCTAssertEqual(state.status, .creating, "a stale deadline must not end the newer attempt")
    }

    func testLateSuccessAfterTheDeadlineIsRejected() {
        var state = PopopxChannelCreationState()
        let attempt = state.begin()
        state.expire(attempt)
        XCTAssertFalse(state.accepts(attempt))
        XCTAssertFalse(state.settle(attempt), "a success after the deadline must not navigate")
        XCTAssertEqual(state.status, .failed, "the retry surface stays up")
    }

    func testLateFailureAfterTheDeadlineIsRejected() {
        var state = PopopxChannelCreationState()
        let attempt = state.begin()
        state.expire(attempt)
        XCTAssertFalse(state.fail(attempt))
        XCTAssertEqual(state.status, .failed)
    }

    func testCancelReturnsIdleAndInvalidatesTheAttempt() {
        var state = PopopxChannelCreationState()
        let attempt = state.begin()
        state.cancel()
        XCTAssertEqual(state.status, .idle)
        XCTAssertFalse(state.accepts(attempt))
        XCTAssertFalse(state.settle(attempt))
        XCTAssertFalse(state.fail(attempt))
        XCTAssertEqual(state.status, .idle, "a late answer must not put the failure surface back")
    }

    func testFailureBeforeTheDeadlineKeepsTheFailureSurface() {
        var state = PopopxChannelCreationState()
        let attempt = state.begin()
        XCTAssertTrue(state.fail(attempt))
        XCTAssertEqual(state.status, .failed)
        XCTAssertFalse(state.settle(attempt), "one attempt cannot both fail and settle")
    }

    func testRetryAfterFailureStartsANewAttempt() {
        var state = PopopxChannelCreationState()
        let failed = state.begin()
        _ = state.fail(failed)
        let retry = state.begin()
        XCTAssertNotEqual(retry, failed)
        XCTAssertEqual(state.status, .creating)
        XCTAssertTrue(state.settle(retry))
        XCTAssertEqual(state.status, .idle)
    }

    func testTheFallbackFenceCoversTheWholeCreationChain() {
        // The chain is the server read + a relay probe round + apiNewPublicGroup through
        // PopopxCreationFailover: the creation command walks relay round trips of its own, so it
        // runs under channelCreateCommandFence (not the 20 s ffiFence), and the failover may
        // issue up to three attempts with backoff. The fallback must sit above that whole chain,
        // not at the single-wait fence it is built from.
        XCTAssertEqual(PopopxTimeouts.channelCreateCommandFence, .seconds(120))
        XCTAssertEqual(PopopxTimeouts.channelCreateFence, .seconds(420))
        let threeAttempts = PopopxTimeouts.channelCreateCommandFence * 3
        XCTAssertGreaterThan(PopopxTimeouts.channelCreateFence, threeAttempts + PopopxTimeouts.ffiFence)
        XCTAssertGreaterThan(PopopxTimeouts.channelCreateCommandFence, PopopxTimeouts.ffiFence)
    }

    func testTheCreateChannelFallbackArmsOnTheChannelCreateFence() throws {
        let view = try String(
            contentsOf: Self.repoRoot.appendingPathComponent("apps/ios/Shared/Views/NewChat/AddChannelView.swift"),
            encoding: .utf8
        )
        let code = PopopxHealthPrivacyTests.strippingComments(view)
        XCTAssertTrue(
            code.contains("Task.sleep(for: PopopxTimeouts.channelCreateFence)"),
            "createChannel must arm its fallback on the channel-create fence"
        )
        XCTAssertEqual(
            code.components(separatedBy: "PopopxAsyncActionGate.defaultTimeout").count - 1, 1,
            "the 15 s action-gate default stays only on the relay-progress stalled timer"
        )
    }

    func testTheCreateChannelProfileStepDoesNotLinkToRelaySettings() throws {
        let view = try String(
            contentsOf: Self.repoRoot.appendingPathComponent("apps/ios/Shared/Views/NewChat/AddChannelView.swift"),
            encoding: .utf8
        )
        let code = PopopxHealthPrivacyTests.strippingComments(view)
        XCTAssertFalse(code.contains("Configure relays"), "the create-channel page must not offer the relay settings row")
        XCTAssertFalse(code.contains("ServersDestination"), "the page must not push relay settings by value")
    }
}

// MARK: - Channel relay ordering by measured health

/// Pins `PopopxChannelRelayOrder`: a fresh TLS probe outranks the stale "Test relay" flag, a probe
/// that came back empty-handed sinks even a relay the flag still calls good, and the caller's order
/// survives inside every tier so health breaks ties without making the choice deterministic.
final class PopopxChannelRelayOrderTests: XCTestCase {
    private func relay(_ n: Int, tested: Bool? = nil) -> UserChatRelay {
        UserChatRelay(
            chatRelayId: Int64(n),
            address: "smp://key\(n)@smp\(n).example.invalid",
            name: "relay \(n)",
            domains: [],
            preset: false,
            tested: tested,
            enabled: true,
            deleted: false
        )
    }

    private func probes(_ round: [(UserChatRelay, Int?, Int64)]) -> [String: PopopxRelayProbe] {
        var result: [String: PopopxRelayProbe] = [:]
        for (relay, latency, completedAt) in round {
            let host = hostFromRelayLink(relay.address)
            result[host] = PopopxRelayProbe(host: host, latencyMs: latency, completedAtMs: completedAt)
        }
        return result
    }

    func testAFreshProbeOutranksTheStaleTestedFlag() {
        let slow = relay(1, tested: false)
        let fast = relay(2)
        let staleGood = relay(3, tested: true)
        let now: Int64 = 1_000_000_000
        let ordered = PopopxChannelRelayOrder.ordered(
            [slow, fast, staleGood],
            probes: probes([(slow, 90, now), (fast, 20, now)]),
            nowMs: now,
            probingAllowed: true
        )
        XCTAssertEqual(ordered.map(\.chatRelayId), [2, 1, 3],
                       "fresh latencies ascending, then the flag the probe just replaced")
    }

    func testMeasuredUnreachableSinksEvenWhenTheStaleFlagSaysTrue() {
        let flaggedGood = relay(1, tested: true)
        let untested = relay(2)
        let now: Int64 = 1_000_000_000
        let ordered = PopopxChannelRelayOrder.ordered(
            [flaggedGood, untested],
            probes: probes([(flaggedGood, nil, now)]),
            nowMs: now,
            probingAllowed: true
        )
        XCTAssertEqual(ordered.map(\.chatRelayId), [2, 1],
                       "a probe that came back empty-handed is newer evidence than the flag")
    }

    func testWithoutFreshEvidenceTheTestedTierWins() {
        let untested = relay(1)
        let failed = relay(2, tested: false)
        let passed = relay(3, tested: true)
        let ordered = PopopxChannelRelayOrder.ordered(
            [untested, failed, passed],
            probes: [:],
            nowMs: 0,
            probingAllowed: true
        )
        XCTAssertEqual(ordered.map(\.chatRelayId), [3, 1, 2])
    }

    func testAnExpiredProbeIsNotEvidence() {
        let expiredFast = relay(1, tested: false)
        let untested = relay(2)
        let now: Int64 = 1_000_000_000
        let ordered = PopopxChannelRelayOrder.ordered(
            [expiredFast, untested],
            probes: probes([(expiredFast, 5, now - PopopxRelaySelector.cacheTtlMs - 1)]),
            nowMs: now,
            probingAllowed: true
        )
        XCTAssertEqual(ordered.map(\.chatRelayId), [2, 1],
                       "a reading past the 10 min TTL must not promote the relay")
    }

    func testTheCallersOrderIsKeptInsideATier() {
        let a = relay(1)
        let b = relay(2)
        let c = relay(3)
        let ordered = PopopxChannelRelayOrder.ordered(
            [c, a, b],
            probes: [:],
            nowMs: 0,
            probingAllowed: true
        )
        XCTAssertEqual(ordered.map(\.chatRelayId), [3, 1, 2],
                       "ties fall back to the caller's shuffle, not to an identity order")
    }

    func testProbingDisabledIgnoresStoredReadings() {
        let testedFalse = relay(1, tested: false)
        let testedNil = relay(2)
        let now: Int64 = 1_000_000_000
        let ordered = PopopxChannelRelayOrder.ordered(
            [testedFalse, testedNil],
            probes: probes([(testedFalse, 1, now)]),
            nowMs: now,
            probingAllowed: false
        )
        XCTAssertEqual(ordered.map(\.chatRelayId), [2, 1],
                       "a probe the policy hides must not steer selection")
    }
}

// MARK: - Operator copy: the brand stands alone

final class PopopxOperatorCopyTests: XCTestCase {

    func testTheOperatorDescriptionNoLongerNamesALimitedCompany() {
        // sampleData1 carries the brand's operator tag, so this reads the card the app actually shows
        // without spelling the retired upstream word in a new line (the brand gate counts those).
        let description = ServerOperator.sampleData1.info.description.joined(separator: " ")
        XCTAssertFalse(description.contains("Ltd"), "the operator card must say POPOPX, not a company suffix")
        XCTAssertTrue(description.contains("POPOPX develops the communication software for POPOPX network."))
    }

    func testTheLegalNameIsTheBrand() {
        let operatorInfo = ServerOperator.sampleData1
        XCTAssertEqual(operatorInfo.legalName, "POPOPX")
        XCTAssertEqual(operatorInfo.legalName_, "POPOPX", "the fallback path must not resurrect the old suffix")
        XCTAssertFalse(operatorInfo.legalName_.contains("Ltd"))
    }
}

// MARK: - sys-cfg single-flight coalescing

final class PopopxServerConfigCoalescerTests: XCTestCase {

    func testANewGenerationIsAdmitted() {
        var coalescer = PopopxServerConfigFrameCoalescer()
        XCTAssertTrue(coalescer.admit(kid: "k1", seq: 7))
        XCTAssertEqual(coalescer.queuedSeq(for: "k1"), 7)
    }

    func testARepeatedSeqIsCoalesced() {
        var coalescer = PopopxServerConfigFrameCoalescer()
        _ = coalescer.admit(kid: "k1", seq: 7)
        XCTAssertFalse(coalescer.admit(kid: "k1", seq: 7), "a duplicate frame must not queue twice")
        XCTAssertFalse(coalescer.admit(kid: "k1", seq: 6), "an older frame can never replace the newest")
        XCTAssertEqual(coalescer.queuedSeq(for: "k1"), 7)
    }

    func testANewerSeqReplacesTheQueuedOne() {
        var coalescer = PopopxServerConfigFrameCoalescer()
        _ = coalescer.admit(kid: "k1", seq: 7)
        XCTAssertTrue(coalescer.admit(kid: "k1", seq: 8))
        XCTAssertEqual(coalescer.queuedSeq(for: "k1"), 8, "only the latest generation of a burst survives")
    }

    func testKidsCoalesceIndependently() {
        var coalescer = PopopxServerConfigFrameCoalescer()
        XCTAssertTrue(coalescer.admit(kid: "k1", seq: 1))
        XCTAssertTrue(coalescer.admit(kid: "k2", seq: 1), "one operator's sequence must not gate another's")
        XCTAssertFalse(coalescer.admit(kid: "k1", seq: 1))
        XCTAssertEqual(coalescer.queuedSeq(for: "k2"), 1)
    }

    func testResetForgetsTheBurst() {
        var coalescer = PopopxServerConfigFrameCoalescer()
        _ = coalescer.admit(kid: "k1", seq: 7)
        coalescer.reset()
        XCTAssertNil(coalescer.queuedSeq(for: "k1"))
        XCTAssertTrue(coalescer.admit(kid: "k1", seq: 7))
    }
}

final class PopopxServerConfigProbeGuardTests: XCTestCase {

    func testThePerServerCeilingStaysAtOrBelowFiveSeconds() {
        XCTAssertLessThanOrEqual(PopopxServerConfigSignalHandler.probeTimeout, .seconds(5),
                                 "the core's relay test waits up to 40 s; one server cannot hold the window that long")
    }

    func testSilenceIsNeverARollbackReason() {
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([]), .inconclusive)
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([.inconclusive]), .inconclusive)
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([.unreachable, .inconclusive]), .inconclusive)
    }

    func testOneReachableRelayKeepsTheConfiguration() {
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([.reachable, .unreachable]), .reachable)
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([.unreachable, .reachable]), .reachable)
    }

    func testTheClusterIsOnlyUnreachableWhenEveryRelayAnsweredNo() {
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([.unreachable]), .unreachable)
        XCTAssertEqual(PopopxServerConfigSignalHandler.aggregateClusterVerdict([.unreachable, .unreachable, .unreachable]), .unreachable)
    }
}

// MARK: - Probe round single-flight

final class PopopxRelayLatencySingleFlightTests: XCTestCase {
    private final class ProbeCounter: @unchecked Sendable {
        private let lock = NSLock()
        private var hosts: [String] = []

        func record(_ host: String) {
            lock.lock()
            defer { lock.unlock() }
            hosts.append(host)
        }

        var total: Int {
            lock.lock()
            defer { lock.unlock() }
            return hosts.count
        }
    }

    func testConcurrentRefreshesShareOneProbeRound() async {
        let counter = ProbeCounter()
        let latency = PopopxRelayLatency()
        let hosts = ["a.example.invalid", "b.example.invalid"]
        let transport: PopopxRelayHandshake = { host, _, _ in
            counter.record(host)
            try? await Task.sleep(nanoseconds: 50_000_000)
            return 12
        }
        async let first = latency.refresh(hosts: hosts, probingAllowed: true, transport: transport)
        async let second = latency.refresh(hosts: hosts, probingAllowed: true, transport: transport)
        let rounds = await (first, second)
        XCTAssertEqual(counter.total, hosts.count, "two callers must share one round, not probe twice")
        XCTAssertEqual(rounds.0.count, hosts.count)
        XCTAssertEqual(rounds.1.count, hosts.count)
    }

    func testAFreshCacheIsNotProbedAgain() async {
        let counter = ProbeCounter()
        let latency = PopopxRelayLatency()
        let hosts = ["a.example.invalid"]
        let transport: PopopxRelayHandshake = { host, _, _ in
            counter.record(host)
            return 5
        }
        _ = await latency.refresh(hosts: hosts, probingAllowed: true, transport: transport)
        _ = await latency.refresh(hosts: hosts, probingAllowed: true, transport: transport)
        XCTAssertEqual(counter.total, hosts.count, "the 10 min cache must absorb the second read")
    }

    func testAProxyOnRefusesToProbeAtAll() async {
        let counter = ProbeCounter()
        let latency = PopopxRelayLatency()
        _ = await latency.refresh(hosts: ["a.example.invalid"], probingAllowed: false, transport: { host, _, _ in
            counter.record(host)
            return 3
        })
        XCTAssertEqual(counter.total, 0, "the proxy gate must win over any stored reading")
    }
}

// MARK: - Messages list row avatar and unread badge

@MainActor
final class PopopxChatRowAvatarAndUnreadTests: XCTestCase {
    private struct RGB: Equatable {
        let r: Int
        let g: Int
        let b: Int
    }

    private func makePNGBase64() throws -> String {
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 4, height: 4))
        let image = renderer.image { context in
            context.cgContext.setFillColor(UIColor.red.cgColor)
            context.cgContext.fill(CGRect(x: 0, y: 0, width: 4, height: 4))
        }
        return try XCTUnwrap(image.pngData()).base64EncodedString()
    }

    private func makeContact(image: String?) -> Contact {
        var contact = Contact.sampleData
        contact.contactId = 7_101
        contact.profile = LocalProfile(
            profileId: 7_101,
            displayName: "alice",
            fullName: "Alice",
            image: image,
            localAlias: ""
        )
        return contact
    }

    private func makeGroup(useRelays: Bool, image: String?) -> GroupInfo {
        var group = GroupInfo.sampleData
        group.groupId = useRelays ? 7_103 : 7_102
        group.useRelays = useRelays
        group.groupProfile = GroupProfile(displayName: "team", fullName: "Team", image: image)
        return group
    }

    private func rgb(_ color: Color, dark: Bool) -> RGB {
        let traits = UITraitCollection(userInterfaceStyle: dark ? .dark : .light)
        let resolved = UIColor(color).resolvedColor(with: traits)
        var red: CGFloat = 0
        var green: CGFloat = 0
        var blue: CGFloat = 0
        var alpha: CGFloat = 0
        if resolved.getRed(&red, green: &green, blue: &blue, alpha: &alpha) {
            return RGB(
                r: Int((red * 255).rounded()),
                g: Int((green * 255).rounded()),
                b: Int((blue * 255).rounded())
            )
        }
        let components = resolved.cgColor.components ?? [0, 0, 0]
        let r = components.count > 2 ? components[0] : components[0]
        let g = components.count > 2 ? components[1] : components[0]
        let b = components.count > 2 ? components[2] : components[0]
        return RGB(
            r: Int((r * 255).rounded()),
            g: Int((g * 255).rounded()),
            b: Int((b * 255).rounded())
        )
    }

    func testDirectContactWithSavedAvatarPrefersTheCustomImage() throws {
        let png = try makePNGBase64()
        let withAvatar = ChatInfo.direct(contact: makeContact(image: png))
        XCTAssertNotNil(imageFromBase64(withAvatar.image), "the fixture PNG must decode through the row's avatar loader")
        let customKind = PopopxChatAvatarResolver.kind(
            for: withAvatar,
            hasCustomAvatar: imageFromBase64(withAvatar.image) != nil
        )
        XCTAssertEqual(customKind, .contactCustomImage)
        XCTAssertNil(customKind.symbolName)
        XCTAssertEqual(customKind.accessibilityIdentifier, "popopx.avatar.contact.custom")

        let withoutAvatar = ChatInfo.direct(contact: makeContact(image: nil))
        XCTAssertNil(imageFromBase64(withoutAvatar.image))
        let fallbackKind = PopopxChatAvatarResolver.kind(
            for: withoutAvatar,
            hasCustomAvatar: imageFromBase64(withoutAvatar.image) != nil
        )
        XCTAssertEqual(fallbackKind, .contactMonogram)
        XCTAssertEqual(fallbackKind.accessibilityIdentifier, "popopx.avatar.contact.monogram")
    }

    func testGroupAndChannelKeepDedicatedIconsEvenWhenTheyCarryAnImage() throws {
        let png = try makePNGBase64()
        let groupInfo = makeGroup(useRelays: false, image: png)
        let channelInfo = makeGroup(useRelays: true, image: png)
        let group = ChatInfo.group(groupInfo: groupInfo, groupChatScope: nil)
        let channel = ChatInfo.group(groupInfo: channelInfo, groupChatScope: nil)
        XCTAssertNotNil(imageFromBase64(group.image))
        XCTAssertNotNil(imageFromBase64(channel.image))

        let groupKind = PopopxChatAvatarResolver.kind(
            for: group,
            hasCustomAvatar: imageFromBase64(group.image) != nil
        )
        let channelKind = PopopxChatAvatarResolver.kind(
            for: channel,
            hasCustomAvatar: imageFromBase64(channel.image) != nil
        )
        XCTAssertEqual(groupKind, .group)
        XCTAssertEqual(groupKind.symbolName, "person.3.fill")
        XCTAssertEqual(groupKind.accessibilityIdentifier, "popopx.avatar.group")
        XCTAssertEqual(groupKind.accessibilityLabelKey, "Group")

        XCTAssertEqual(channelKind, .channel)
        XCTAssertEqual(channelKind.symbolName, "megaphone.fill")
        XCTAssertEqual(channelKind.accessibilityIdentifier, "popopx.avatar.channel")
        XCTAssertEqual(channelKind.accessibilityLabelKey, "Channel")
    }

    func testAvatarContainersUseDistinctGroupAndChannelColors() {
        let contactLight = rgb(PopopxChatAvatarStyle.contactFallback.fill, dark: false)
        let groupLight = rgb(PopopxChatAvatarStyle.group.fill, dark: false)
        let channelLight = rgb(PopopxChatAvatarStyle.channel.fill, dark: false)
        XCTAssertEqual(groupLight, RGB(r: 88, g: 86, b: 214))
        XCTAssertEqual(channelLight, RGB(r: 251, g: 235, b: 210))
        XCTAssertEqual(contactLight, RGB(r: 227, g: 228, b: 234))
        XCTAssertNotEqual(groupLight, channelLight)
        XCTAssertNotEqual(groupLight, contactLight)
        XCTAssertNotEqual(channelLight, contactLight)

        let contactDark = rgb(PopopxChatAvatarStyle.contactFallback.fill, dark: true)
        let groupDark = rgb(PopopxChatAvatarStyle.group.fill, dark: true)
        let channelDark = rgb(PopopxChatAvatarStyle.channel.fill, dark: true)
        XCTAssertEqual(groupDark, RGB(r: 125, g: 122, b: 255))
        XCTAssertEqual(channelDark, RGB(r: 58, g: 47, b: 20))
        XCTAssertNotEqual(groupDark, channelDark)
        XCTAssertNotEqual(groupDark, contactDark)
        XCTAssertNotEqual(channelDark, contactDark)

        XCTAssertEqual(rgb(PopopxChatAvatarStyle.group.ink, dark: false), RGB(r: 255, g: 255, b: 255))
        XCTAssertEqual(rgb(PopopxChatAvatarStyle.group.ink, dark: true), RGB(r: 10, g: 10, b: 31))
        XCTAssertEqual(rgb(PopopxChatAvatarStyle.channel.ink, dark: false), RGB(r: 178, g: 94, b: 9))
        XCTAssertEqual(rgb(PopopxChatAvatarStyle.channel.ink, dark: true), RGB(r: 255, g: 214, b: 10))
    }

    func testUnreadBadgeVisibilityCapAndShape() throws {
        XCTAssertNil(PopopxUnreadBadgeState(count: 0))
        XCTAssertNil(PopopxUnreadBadgeState(count: -5))

        let one = try XCTUnwrap(PopopxUnreadBadgeState(count: 1))
        XCTAssertEqual(one.text, "1")
        XCTAssertEqual(one.shape, .circle)

        let nine = try XCTUnwrap(PopopxUnreadBadgeState(count: 9))
        XCTAssertEqual(nine.text, "9")
        XCTAssertEqual(nine.shape, .circle)

        let ten = try XCTUnwrap(PopopxUnreadBadgeState(count: 10))
        XCTAssertEqual(ten.text, "10")
        XCTAssertEqual(ten.shape, .capsule)

        let ninetyNine = try XCTUnwrap(PopopxUnreadBadgeState(count: 99))
        XCTAssertEqual(ninetyNine.text, "99")
        XCTAssertEqual(ninetyNine.shape, .capsule)

        let hundred = try XCTUnwrap(PopopxUnreadBadgeState(count: 100))
        XCTAssertEqual(hundred.text, "99+")
        XCTAssertEqual(hundred.shape, .capsule)

        let many = try XCTUnwrap(PopopxUnreadBadgeState(count: 1_234))
        XCTAssertEqual(many.count, 1_234)
        XCTAssertEqual(many.text, "99+")
        XCTAssertEqual(many.shape, .capsule)
    }

    func testUnreadBadgeUsesRedFillWhiteDigitsAndRowColorRimInBothModes() {
        XCTAssertEqual(rgb(PopopxUnreadBadgeStyle.fill(for: .light), dark: false), RGB(r: 255, g: 59, b: 48))
        XCTAssertEqual(rgb(PopopxUnreadBadgeStyle.fill(for: .dark), dark: true), RGB(r: 255, g: 69, b: 58))
        XCTAssertEqual(rgb(PopopxUnreadBadgeStyle.ink, dark: false), RGB(r: 255, g: 255, b: 255))
        XCTAssertEqual(rgb(PopopxUnreadBadgeStyle.ink, dark: true), RGB(r: 255, g: 255, b: 255))
        XCTAssertEqual(rgb(PopopxUnreadBadgeStyle.rim, dark: false), RGB(r: 255, g: 255, b: 255))
        XCTAssertEqual(rgb(PopopxUnreadBadgeStyle.rim, dark: true), RGB(r: 28, g: 28, b: 30))
        XCTAssertGreaterThanOrEqual(PopopxUnreadBadgeStyle.rimWidth, 1.5)
        XCTAssertLessThanOrEqual(PopopxUnreadBadgeStyle.rimWidth, 2)
        XCTAssertEqual(PopopxUnreadBadgeStyle.accessibilityIdentifier, "popopx.avatar.unreadBadge")
    }
}


// MARK: - Info sheet close button and dismiss path

final class PopopxInfoSheetDismissTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // POPOPX Snapshots
        .deletingLastPathComponent() // ios
        .deletingLastPathComponent() // apps
        .deletingLastPathComponent() // repo root

    private func source(_ relativePath: String) throws -> String {
        let url = Self.repoRoot.appendingPathComponent(relativePath)
        return Self.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    func testCloseButtonIdentifiersMatchContract() {
        XCTAssertEqual(PopopxInfoSheetClose.groupIdentifier, "popopx.groupInfo.closeButton")
        XCTAssertEqual(PopopxInfoSheetClose.channelIdentifier, "popopx.channelInfo.closeButton")
        XCTAssertEqual(PopopxInfoSheetClose.contactIdentifier, "popopx.contactInfo.closeButton")
        XCTAssertEqual(PopopxInfoSheetClose.identifier(isChannel: false), "popopx.groupInfo.closeButton")
        XCTAssertEqual(PopopxInfoSheetClose.identifier(isChannel: true), "popopx.channelInfo.closeButton")
    }

    @MainActor
    func testCloseButtonViewCarriesTitleIdentifierAndInvokesAction() {
        var invoked = false
        let title = NSLocalizedString("Close", comment: "")
        let button = PopopxInfoSheetCloseButton(
            title: title,
            identifier: PopopxInfoSheetClose.groupIdentifier,
            action: { invoked = true }
        )
        XCTAssertFalse(button.title.isEmpty)
        XCTAssertEqual(button.title, title)
        XCTAssertEqual(button.identifier, "popopx.groupInfo.closeButton")
        button.action()
        XCTAssertTrue(invoked, "the shared close button must run its dismiss action")
    }

    func testSharedCloseButtonExposesAccessibilityAndIdentifier() throws {
        let code = try source("apps/ios/Shared/Views/Helpers/AppSheet.swift")
        XCTAssertTrue(code.contains("struct PopopxInfoSheetCloseButton: View"))
        XCTAssertTrue(code.contains("Button(title, action: action)"))
        XCTAssertTrue(code.contains(".accessibilityLabel(Text(verbatim: title))"))
        XCTAssertTrue(code.contains(".accessibilityIdentifier(identifier)"))
    }

    func testGroupInfoSheetHasToolbarCloseButtonWiredToDismiss() throws {
        let code = try source("apps/ios/Shared/Features/ChatInfo/PopopxGroupChatInfoView.swift")
        XCTAssertTrue(code.contains("ToolbarItem(placement: .confirmationAction)"))
        XCTAssertTrue(code.contains("PopopxInfoSheetCloseButton("))
        XCTAssertTrue(code.contains("title: Copy.close"))
        XCTAssertTrue(code.contains("identifier: PopopxInfoSheetClose.identifier(isChannel: groupInfo.isChannel)"))
        XCTAssertTrue(code.contains("action: { dismiss() }"))
        XCTAssertTrue(code.contains(".presentationDragIndicator(.visible)"))
        XCTAssertTrue(code.contains(".interactiveDismissDisabled(false)"))
        XCTAssertTrue(code.contains("static let close = NSLocalizedString(\"Close\", comment: \"\")"))
    }

    func testChannelInfoUsesTheSameDismissableToolbarCloseButton() throws {
        let code = try source("apps/ios/Shared/Features/ChatInfo/PopopxGroupChatInfoView.swift")
        XCTAssertTrue(code.contains("PopopxInfoSheetClose.identifier(isChannel: groupInfo.isChannel)"),
                      "channels share this view and must expose the channel close identifier")
    }

    func testContactInfoSheetHasToolbarCloseButtonWiredToDismiss() throws {
        let code = try source("apps/ios/Shared/Features/ChatInfo/PopopxChatInfoView.swift")
        XCTAssertTrue(code.contains("ToolbarItem(placement: .confirmationAction)"))
        XCTAssertTrue(code.contains("PopopxInfoSheetCloseButton("))
        XCTAssertTrue(code.contains("title: Copy.close"))
        XCTAssertTrue(code.contains("identifier: PopopxInfoSheetClose.contactIdentifier"))
        XCTAssertTrue(code.contains("action: { dismiss() }"))
        XCTAssertTrue(code.contains(".presentationDragIndicator(.visible)"))
        XCTAssertTrue(code.contains(".interactiveDismissDisabled(false)"))
        XCTAssertTrue(code.contains("static let close = NSLocalizedString(\"Done\", comment: \"\")"))
    }

    func testCloseAndDoneLocalizationKeysExistInEveryLocale() throws {
        let root = Self.repoRoot.appendingPathComponent("apps/ios")
        let folders = try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "lproj" }
        XCTAssertEqual(folders.count, 21, "the app ships 21 localized string tables")
        for folder in folders {
            let strings = try String(contentsOf: folder.appendingPathComponent("Localizable.strings"), encoding: .utf8)
            XCTAssertTrue(strings.contains("\"Close\" ="), "\(folder.lastPathComponent) is missing the Close key")
            XCTAssertTrue(strings.contains("\"Done\" ="), "\(folder.lastPathComponent) is missing the Done key")
        }
    }

    func testCommentStrippingKeepsCodeAndDropsProse() {
        let prose = "// dismiss() in a comment must not count\nlet x = 1 /* PopopxInfoSheetCloseButton */\n"
        let stripped = Self.strippingComments(prose)
        XCTAssertFalse(stripped.contains("dismiss()"))
        XCTAssertFalse(stripped.contains("PopopxInfoSheetCloseButton"))
        XCTAssertTrue(stripped.contains("let x = 1"))
        XCTAssertTrue(Self.strippingComments("Button(Copy.close) { dismiss() }\n").contains("dismiss()"))
    }

    private static func strippingComments(_ source: String) -> String {
        var output = String()
        output.reserveCapacity(source.count)
        var index = source.startIndex
        var inBlock = false
        var inLine = false
        var inString = false
        var escaped = false
        while index < source.endIndex {
            let char = source[index]
            let nextIndex = source.index(after: index)
            let next: Character? = nextIndex < source.endIndex ? source[nextIndex] : nil
            if inLine {
                if char == "\n" {
                    inLine = false
                    output.append(char)
                }
            } else if inBlock {
                if char == "*", next == "/" {
                    inBlock = false
                    index = nextIndex
                } else if char == "\n" {
                    output.append(char)
                }
            } else if inString {
                output.append(char)
                if escaped {
                    escaped = false
                } else if char == "\\" {
                    escaped = true
                } else if char == "\"" {
                    inString = false
                }
            } else if char == "/", next == "/" {
                inLine = true
                index = nextIndex
            } else if char == "/", next == "*" {
                inBlock = true
                index = nextIndex
            } else {
                output.append(char)
                if char == "\"" {
                    inString = true
                }
            }
            index = source.index(after: index)
        }
        return output
    }
}
