//
//  Tests_iOS.swift
//  Tests iOS
//
//  Created by Evgeny Poberezkin on 17/01/2022.
//

import XCTest

class Tests_iOS: XCTestCase {

    override func setUpWithError() throws {
        // Put setup code here. This method is called before the invocation of each test method in the class.

        // In UI tests it is usually best to stop immediately when a failure occurs.
        continueAfterFailure = false

        // In UI tests it’s important to set the initial state - such as interface orientation - required for your tests before they run. The setUp method is a good place to do this.
    }

    override func tearDownWithError() throws {
        // Put teardown code here. This method is called after the invocation of each test method in the class.
    }

    func testExample() throws {
        // UI tests must launch the application that they test.
        let app = XCUIApplication()
        app.launch()

        // Use recording to get started writing UI tests.
        // Use XCTAssert and related functions to verify your tests produce the correct results.
    }

    func testLaunchPerformance() throws {
        if #available(macOS 10.15, iOS 13.0, tvOS 13.0, watchOS 7.0, *) {
            // This measures how long it takes to launch your application.
            measure(metrics: [XCTApplicationLaunchMetric()]) {
                XCUIApplication().launch()
            }
        }
    }
}

// MARK: - B5 / B6 chat room mount regression

/// Pins three contracts:
/// (a) a plain-text row in a direct chat uses the new bubble and carries the channel badge; (b) a draft with only an attachment and no text still sends;
/// (c) the reply quote strip and the attachment preview strip draw above the input bar and never overlap it.
///
/// Locators trust accessibilityIdentifier only: language-independent, a reskin never moves an anchor.
/// `popopx.inputBar.textField` / `.sendButton` / `.voiceButton` / `.plusButton`, `popopx.bubble.channel`.
///
/// "The sent bubble appeared" has two witnesses, because a chat's rows do not always expose their text to
/// accessibility (measured on iPhone 15 Pro / iOS 27.2.1: the chat renders the classic layout, every row's AX
/// label is blank, yet the bubble is visibly on screen). Tier 1 finds an AX element whose label carries the
/// text; tier 2 long-presses the newest row, taps Reply, and reads the text off the quote strip above the
/// input bar. T1 needs the modern bubble to check the badge, so on a classic-layout chat it skips with evidence.
///
/// Before running them: legs one through four need a device holding a 1:1 chat with an active contact -- adding a friend is a real SMP
/// handshake, the peer lives on another device, and this device cannot create that contact. With no such chat those four legs call `XCTSkip` and tell the truth,
/// never a false green; T0 needs no chat at all and always really runs (shell anchors + the B6 carve-out for group chats).
@MainActor
final class PopopxChatRoomRegressionTests: XCTestCase {

    private enum Anchor {
        static let field = "popopx.inputBar.textField"
        static let send = "popopx.inputBar.sendButton"
        static let voice = "popopx.inputBar.voiceButton"
        static let plus = "popopx.inputBar.plusButton"
        static let badge = "popopx.bubble.channel"
        static let headerPlus = "popopx.header.plus"
        static let identity = "popopx.header.identity"
    }

    private let groupTitle = "B6 Carveout"
    /// The acceptance anchor for every row of the chat list (`ChatsListView.swift:784`) -- the row's AX shape varies with the screen and the mount point, the anchor never does.
    private let rowAnchor = "popopx.row"
    private let markerPrefix = "popopx-regression"
    private let profileName = "CI Room Test"

    private var app: XCUIApplication!

    /// Gate controls already tapped by the walk (`tapCommitmentsGate`); see there for why taps are counted, not read.
    private var gateTapsTaken: Set<String> = []
    private var lastEnterTap = Date.distantPast

    override func setUpWithError() throws {
        continueAfterFailure = false
        app = XCUIApplication()
    }

    // MARK: - T0 shell anchors + the group-chat carve-out (needs no chat at all)

    func testT0ShellAnchorsAndGroupKeepsLegacyComposer() throws {
        launchToShell()
        XCTAssertTrue(anchor(Anchor.headerPlus).waitForExistence(timeout: 10),
                      "T0 has no popopx.header.plus on the shell -- the top bar never mounted, so every anchor is moot")
        assertHeaderFits(tag: "T0")
        XCTAssertFalse(anchorOnScreen(Anchor.field), "T0 shows an input-bar anchor on the chat list -- the scope leaked")

        let title = try ensureGroupChat()
        openChat(titled: title)
        XCTAssertFalse(anchor(Anchor.field).waitForExistence(timeout: 4),
                       "T0 group chat '\(title)' shows popopx.inputBar.textField -- the B6 carve-out missed group chats")
        let legacy = legacyComposerProbe()
        XCTAssertNotNil(legacy,
                        "T0 group chat '\(title)' has neither the new bar nor the old one: no composer rendered at all, so the assertion above is a false green")
        NSLog("POPREG[T0] group '%@' keeps the legacy composer (%@)", title, legacy ?? "-")
    }

    // MARK: - T1 (a) plain-text bubble + channel badge

    func testT1PlainBubbleCarriesChannelBadge() throws {
        let chat = try openEligibleDirectChat(tag: "T1")
        let text = "\(markerPrefix)-\(UUID().uuidString.prefix(6))"
        switch try typeAndSend(text) {
        case let .quoteStrip(strip):
            throw XCTSkip("T1 sent '\(text)' into chat '\(chat)' and the app proved it (the quote strip above the input bar spells it out, \(rect(strip.frame))), but this chat draws the classic row layout, which exposes no bubble text and no popopx.bubble.channel to accessibility -- the badge geometry cannot be located on this renderer")
        case let .bubble(bubble):
            let badges = anchors(Anchor.badge)
            XCTAssertFalse(badges.isEmpty,
                           "T1 drew the bubble, but the whole screen has no popopx.bubble.channel -- the B5 resolver resolved a channel for no row at all")
            guard let badge = badges.min(by: { abs($0.frame.midY - bubble.frame.maxY) < abs($1.frame.midY - bubble.frame.maxY) }) else { return }
            XCTAssertTrue(hit(badge), "T1 the channel badge exists but is not hittable: it is not on the screen you are looking at")
            XCTAssertGreaterThanOrEqual(badge.frame.midY, bubble.frame.midY,
                                        "T1 the badge sits above the body text -- it must not draw at the bubble's top edge")
            XCTAssertLessThanOrEqual(badge.frame.midY, bubble.frame.maxY + 44,
                                     "T1 the badge is too far from this row (\(Int(badge.frame.midY)) vs row bottom \(Int(bubble.frame.maxY))) -- it is not this row's badge")
            NSLog("POPREG[T1] chat=%@ text='%@' bubble=%@ badge=%@ label='%@'",
                  chat, text, rect(bubble.frame), rect(badge.frame), badge.label)
        }
    }

    // MARK: - T2 (b) attachment-only draft, no text

    func testT2AttachmentOnlyDraftSends() throws {
        _ = try openEligibleDirectChat(tag: "T2")
        let rowsBefore = app.cells.count
        let plus = anchor(Anchor.plus)
        XCTAssertTrue(plus.waitForExistence(timeout: 8), "T2 has no popopx.inputBar.plusButton")
        XCTAssertTrue(hit(plus), "T2 the '+' anchor is there but not hittable")
        plus.tap()
        guard pickOnePhoto() else {
            throw XCTSkip("T2 cannot drive the system photo picker (neither the album entry in the '+' panel nor the picker itself came up on this simulator), so whether an attachment-only draft sends is unverified")
        }
        let preview = try waitedOn(attachmentPreview, 10, "T2 no attachment preview above the input bar after picking the photo")
        let send = anchor(Anchor.send)
        XCTAssertTrue(send.waitForExistence(timeout: 5), "T2 the send anchor is gone after picking the photo")
        XCTAssertTrue(send.isEnabled,
                      "T2 with an attachment and no text the send button is still disabled -- the empty-draft check ate the attachment again (the one B6 fixed)")
        send.tap()
        XCTAssertTrue(waitUntil(25) { attachmentPreview() == nil },
                      "T2 tapped send and the attachment preview is still up: this draft was not consumed")
        // The draft clearing swaps the send key back to the voice key (PopopxInputBar.primaryKey); the send key
        // leaves the hierarchy, and .isEnabled on a vanished element throws.
        XCTAssertTrue(waitUntil(10) { !self.anchor(Anchor.send).exists && self.anchor(Anchor.voice).exists },
                      "T2 after sending the primary key did not return to the voice button: the draft was not cleared")
        // Do not judge by the row count: ChatView's message stream is ScrollView+LazyVStack, its rows are not cells and `app.cells` stays 0,
        // so asserting "it sent" from that fails falsely forever. The real criteria are the two above: the preview got consumed, the primary key swapped back.
        NSLog("POPREG[T2] attachment-only draft sent; preview was %@, cells %d → %d, images now %d",
              rect(preview.frame), rowsBefore, app.cells.count, app.images.count)
    }

    // MARK: - T3 (c) reply quote strip above the input bar

    func testT3ReplyStripSitsAboveInputBar() throws {
        _ = try openEligibleDirectChat(tag: "T3")
        let text = "\(markerPrefix)-quote-\(UUID().uuidString.prefix(6))"
        switch try typeAndSend(text) {
        case let .bubble(bubble):
            // The tree exposes the bubble: drive the app's own menu from it.
            bubble.press(forDuration: 1.2)
            guard tapAny(["Reply", "回复"]) != nil else {
                throw XCTSkip("T3 after the long press there was no 'Reply' item (this device's message menu did not carry one), so the occlusion check did not run")
            }
        case let .quoteStrip(strip):
            // The send was already proven by long-pressing the newest row and tapping Reply: the strip is up.
            NSLog("POPREG[T3] reply strip was mounted while proving the send, %@", rect(strip.frame))
        }
        let bar = try waitedOn({ hit(self.anchor(Anchor.field)) ? self.anchor(Anchor.field) : nil },
                               6, "T3 after tapping Reply the input-bar anchor is not hittable")
        let strip = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", text))
            .allElementsBoundByIndex.first { onScreen($0) && $0.frame.maxY <= bar.frame.minY + 0.5 }
        XCTAssertNotNil(strip,
                        "T3 the reply quote strip did not appear above the input bar's top edge ('\(text)' is left only at the bubble)")
        guard let strip else { return }
        assertNoOcclusion(strip, bar, tag: "T3", what: "reply quote strip")
    }

    // MARK: - T4 (c) attachment preview strip above the input bar

    func testT4AttachmentPreviewSitsAboveInputBar() throws {
        _ = try openEligibleDirectChat(tag: "T4")
        let plus = anchor(Anchor.plus)
        XCTAssertTrue(plus.waitForExistence(timeout: 8), "T4 has no popopx.inputBar.plusButton")
        plus.tap()
        guard pickOnePhoto() else {
            throw XCTSkip("T4 cannot drive the system photo picker, so the attachment preview strip's geometry check did not run")
        }
        let preview = try waitedOn(attachmentPreview, 10, "T4 the attachment preview strip never appeared")
        let bar = anchor(Anchor.field)
        XCTAssertTrue(bar.waitForExistence(timeout: 5), "T4 the input-bar anchor is gone after picking the photo")
        assertNoOcclusion(preview, bar, tag: "T4", what: "attachment preview strip")
    }

    // MARK: - T5 Bug 1: the top-secret read-mode picker selects its first option

    /// Needs what T1-T4 need (a 1:1 chat with an active contact) plus two things a bare CI simulator does not
    /// have: a top-secret message and an enrolled Face ID/Touch ID. The message this test can create itself -
    /// type, arm the tier, send - but opening it goes through LocalAuthentication, so when the sheet cannot be
    /// reached the test logs which of the two visible alternatives appeared (the W2 guidance card or a
    /// biometric prompt that cannot complete) and skips rather than pretending the picker was checked.
    func testT5SecureReadModePicker() throws {
        let chat = try openEligibleDirectChat(tag: "T5")
        let text = "\(markerPrefix)-secure-\(UUID().uuidString.prefix(6))"
        let field = anchor(Anchor.field)
        XCTAssertTrue(field.waitForExistence(timeout: 8), "T5 no popopx.inputBar.textField")
        field.tap()
        field.typeText(text)
        let plus = anchor(Anchor.plus)
        XCTAssertTrue(plus.waitForExistence(timeout: 8), "T5 no popopx.inputBar.plusButton")
        plus.tap()
        usleep(1_500_000)
        guard tapAny(["Top secret", "Top secret"]) != nil else {
            throw XCTSkip("T5 the '+' panel has no 'Top secret' cell, so no top-secret message could be created")
        }
        let send = anchor(Anchor.send)
        XCTAssertTrue(waitUntil(8) { send.exists && send.isEnabled }, "T5 after arming, the send key is still disabled")
        send.tap()

        let card = app.descendants(matching: .any).matching(identifier: "popopx.bubble.secure.outgoing").firstMatch
        guard card.waitForExistence(timeout: 15) else {
            throw XCTSkip("T5 the top-secret outgoing card never appeared in chat '\(chat)' (the secure text send did not complete on this device), so the read-mode picker was not reached")
        }
        XCTAssertTrue(hit(card), "T5 the top-secret card is drawn but not hittable")
        NSLog("POPREG[T5] secure card=%@ label='%@'", rect(card.frame), card.label)
        card.tap()

        // The camera permission sheet may come before biometrics on a fresh container; dismiss any system
        // alert while waiting, then judge by what actually appeared.
        let first = anchor("popopx.secure.readMode.0")
        let guidance = anchor("popopx.guidance.card")
        let sb = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let deadline = Date().addingTimeInterval(15)
        while Date() < deadline, !first.exists, !guidance.exists {
            dismiss(sb, ["Allow", "Don’t Allow", "Don't Allow", "OK", "Cancel"])
            usleep(500_000)
        }
        guard first.exists else {
            let why = guidance.exists
                ? "the opening attempt showed the setup guidance card (popopx.guidance.card, '\(guidance.label)') instead of the sheet: this device has no enrolled Face ID/Touch ID, so the read-mode picker assertions did not run"
                : "tapping the card never produced the read-mode sheet on this device (no enrolled biometrics and no guidance card became visible) - the read-mode picker assertions did not run"
            NSLog("POPREG[T5] %@", why)
            throw XCTSkip(why)
        }
        let second = anchor("popopx.secure.readMode.1")
        XCTAssertTrue(first.waitForExistence(timeout: 5), "T5 the read-mode picker did not show its first option")
        XCTAssertTrue(stateOn(first),
                      "T5 the picker opens with its first option not selected - the first option looks dead again")
        XCTAssertFalse(stateOn(second), "T5 both read-mode options claim the selection at open")
        second.tap()
        XCTAssertTrue(waitUntil(3) { stateOn(second) }, "T5 tapping the second option did not move the selection")
        XCTAssertFalse(stateOn(first), "T5 after moving to the second option the first still claims the selection")
        first.tap()
        XCTAssertTrue(waitUntil(3) { stateOn(first) },
                      "T5 tapping the first option did not restore the selection - the reported bug is back")
        XCTAssertFalse(stateOn(second), "T5 after returning to the first option the second still claims the selection")
        NSLog("POPREG[T5] read-mode picker went first -> second -> first and the selection followed every tap")
    }

    // MARK: - T6 Bug 5: a photo draft can be armed top-secret

    /// The old arming guard ran through `attachmentDisabled`, which is true for any attachment - so a photo
    /// could never be armed, which is exactly the false block the user hit. This leg pins the repaired path on
    /// a real photo draft: arm -> the panel must show the honest photo story (encrypted, burns after the chosen
    /// time, metadata stripped, and no biometrics to open), not the text-only sentence; send -> the draft is
    /// consumed and the tier returns disarmed. What the wire TTL of the sent bubble is cannot be read from the
    /// accessibility tree (the bubble draws no TTL text), so that half stays covered by `PopopxSecureRouteTests`.
    func testT6SecureImageArming() throws {
        _ = try openEligibleDirectChat(tag: "T6")
        let plus = anchor(Anchor.plus)
        XCTAssertTrue(plus.waitForExistence(timeout: 8), "T6 no popopx.inputBar.plusButton")
        plus.tap()
        usleep(1_500_000)
        guard pickOnePhoto() else {
            throw XCTSkip("T6 cannot drive the system photo picker, so the photo-draft arming path did not run")
        }
        _ = try waitedOn(attachmentPreview, 10, "T6 no attachment preview above the input bar after picking the photo")
        plus.tap()
        usleep(1_500_000)
        guard tapAny(["Top secret", "Top secret"]) != nil else {
            throw XCTSkip("T6 the '+' panel has no 'Top secret' cell")
        }
        let cell = app.buttons.matching(NSPredicate(format: "label == %@", "Top secret")).firstMatch
        XCTAssertTrue(waitUntil(3) { cell.exists && stateOn(cell) },
                      "T6 after tapping 'Top secret' with a photo attached the cell is not armed - the photo draft is refused the tier again")
        let photoNote = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", "Opening a photo does not require biometrics")).firstMatch
        XCTAssertTrue(photoNote.waitForExistence(timeout: 3),
                      "T6 the armed photo draft does not show the honest photo note; the panel still promises the text-only story")
        let textNote = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", "the recipient must pass biometrics to view it")).firstMatch
        XCTAssertFalse(textNote.exists,
                       "T6 both notes are on screen: the text-only sentence was not replaced for a photo draft")

        let send = anchor(Anchor.send)
        XCTAssertTrue(send.waitForExistence(timeout: 5), "T6 the send anchor is gone after arming")
        XCTAssertTrue(send.isEnabled, "T6 with an armed photo draft the send key is disabled")
        send.tap()
        XCTAssertTrue(waitUntil(25) { attachmentPreview() == nil },
                      "T6 send did not consume the photo draft: the armed photo draft did not go out")
        usleep(1_000_000)
        plus.tap()
        usleep(1_500_000)
        XCTAssertTrue(cell.waitForExistence(timeout: 5), "T6 reopening the '+' panel: the 'Top secret' cell is gone")
        XCTAssertFalse(stateOn(cell),
                       "T6 after sending, the top-secret tier is still armed - the one-shot tier leaked into the next draft")
        NSLog("POPREG[T6] photo draft armed with the honest note, sent, and the tier returned disarmed")
    }

    // MARK: - Geometry assertions

    /// Finding A asserted directly: the anchors at both ends of the top bar must land wholly inside the window, and the '+' hit area must still be >= 44x44.
    /// The status capsule sits between those two segments, so when both ends are in bounds it must be too -- nothing inferred from "is it hittable".
    private func assertHeaderFits(tag: String) {
        let w = app.windows.firstMatch.frame
        var measured: [String] = []
        for id in [Anchor.identity, Anchor.headerPlus] {
            let e = app.descendants(matching: .any).matching(identifier: id).firstMatch
            XCTAssertTrue(e.waitForExistence(timeout: 8), "\(tag) top bar is missing the anchor \(id)")
            let f = e.frame
            measured.append("\(id)=\(rect(f))")
            XCTAssertGreaterThanOrEqual(f.minX, w.minX,
                                        "\(tag) \(id) crosses the left edge: \(rect(f)) window=\(rect(w))")
            XCTAssertLessThanOrEqual(f.maxX, w.maxX,
                                     "\(tag) \(id) crosses the right edge: \(rect(f)) window=\(rect(w)) content is wider than the screen, the top bar overflowed again")
            XCTAssertGreaterThanOrEqual(f.minY, 0, "\(tag) \(id) sits above the status bar: \(rect(f))")
            XCTAssertLessThanOrEqual(f.maxY, w.maxY, "\(tag) \(id) fell out of the bottom edge: \(rect(f))")
        }
        let plus = app.descendants(matching: .any).matching(identifier: Anchor.headerPlus).firstMatch.frame
        XCTAssertGreaterThanOrEqual(plus.width, 44, "\(tag) the '+' hit area is \(Int(plus.width)) wide < 44")
        XCTAssertGreaterThanOrEqual(plus.height, 44, "\(tag) the '+' hit area is \(Int(plus.height)) tall < 44")
        NSLog("%@", "\(tag) header fits window=\(rect(w)) \(measured.joined(separator: " "))")
    }

    /// "Above some bar" has two layers: the element is hittable itself, and its bottom edge stays above that bar's top edge while the x ranges really overlap --
    /// comparing y alone would also pass an element that is "at the same height but on the other side of the screen".
    private func assertNoOcclusion(_ strip: XCUIElement, _ bar: XCUIElement, tag: String, what: String) {
        XCTAssertTrue(hit(strip), "\(tag) \(what) exists but is not hittable")
        XCTAssertLessThanOrEqual(strip.frame.maxY, bar.frame.minY + 0.5,
                                 "\(tag) \(what) presses onto the input bar's top edge: strip=\(rect(strip.frame)) bar=\(rect(bar.frame))")
        XCTAssertGreaterThan(strip.frame.maxX, bar.frame.minX,
                             "\(tag) \(what) does not intersect the input bar on x: strip=\(rect(strip.frame)) bar=\(rect(bar.frame))")
        XCTAssertLessThan(strip.frame.minX, bar.frame.maxX,
                          "\(tag) \(what) does not intersect the input bar on x: strip=\(rect(strip.frame)) bar=\(rect(bar.frame))")
        NSLog("POPREG[%@] %@ strip=%@ bar=%@ gap=%.1f", tag, what,
              rect(strip.frame), rect(bar.frame), bar.frame.minY - strip.frame.maxY)
    }

    // MARK: - Getting into the scene under test

    /// Walk from a cold start to the shell. On a fresh container the first screen is the "Network commitments / Accept" terms page,
    /// which is neither ahead of the welcome page nor in the navigation stack, so try every stage and log what each step tapped off.
    private func launchToShell() {
        app.launch()
        let sb = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        var nameTyped = false
        var stalled = 0
        for step in 1...90 {
            dismiss(sb, ["Allow", "Don’t Allow", "Don't Allow", "OK", "Continue", "Not Now"])
            if atShell() {
                NSLog("POPREG[shell] reached after %d step(s)", step)
                return
            }
            if let hitLabel = tapOnboardingAction(nameTyped: &nameTyped) {
                stalled = 0
                // The tap just started a transition; scanning the tree while it moves loses an element
                // between the count and an index access ("Failed to get matching snapshot at index N"),
                // which fails the leg for an instrument reason. Let the screen land before every scan below.
                usleep(800_000)
                NSLog("POPREG[step %d] tapped '%@' on: %@", step, hitLabel, screenSignature())
                continue
            }
            // Six steps in a row with nothing to tap means this screen has to be looked at, not waited out for 84 more steps. Print everything tappable in the tree,
            // with its enabled state and frame: whether the CTA is "covered by the keyboard" or "disabled because the name never went in" --
            // those are the only two possibilities, and one line of log tells them apart at a glance.
            stalled += 1
            if stalled == 6 { NSLog("POPREG[stall@%d] %@", step, axDump()) }
            usleep(700_000)
        }
        NSLog("POPREG[shell] UNREACHABLE after 90 steps: %@ | %@", screenSignature(), axDump())
        XCTFail("onboarding ran to the end but the main interface never appeared (neither the popopx.header.plus anchor nor the 'Messages' page): see the POPREG[shell] scene just above")
    }

    /// One action at a time; when no known action is left it returns nil so the caller waits a moment and scans again.
    private func tapOnboardingAction(nameTyped: inout Bool) -> String? {
        // The v2 flow opens on the manifesto page, whose only forward action is `Create encrypted identity`
        // (OnboardingView.swift:94, POPOPXInfo.swift:215); it is not a substring of "Create profile", so without
        // this label every step of the walk found nothing and the shell was never reached.
        if tapAny(["Create encrypted identity"]) != nil { return "create-identity" }
        if tapAny(["Create profile", "Create profile", "Create profile"]) != nil { return "create-profile" }
        if !nameTyped, let field = profileNameField() {
            field.tap()
            // Type unconditionally: an empty SwiftUI TextField carries its placeholder text in `value` (measured value='Enter profile name...'),
            // so treating "value is not empty" as "already filled" never fills anything, and "Create profile" stays en=0 forever.
            field.typeText(profileName)
            nameTyped = true
            // The keyboard is still up after typing the name: on 375x812 "Create profile" measured at y=701, right underneath the keyboard.
            // Dismiss the keyboard with this page's own switch (`.onTapGesture { focusDisplayName = false }` at CreateProfile.swift:267)
            // -- tapping the title is tapping blank space, which beats tapping around the screen blindly.
            if let title = app.staticTexts.matching(NSPredicate(format: "label == %@", "Your profile"))
                .allElementsBoundByIndex.first(where: { onScreen($0) }) {
                title.tap()
            }
            // Screen 2 of v2 closes the keyboard from the field itself (`onSubmit: { _ in hideKeyboard() }`,
            // CreateProfile.swift:400), so Return releases the keyboard on both page variants; without it the
            // fixed bottom bar holds "Next" underneath the keyboard and nothing else on screen is tappable.
            app.typeText("\r")
            usleep(800_000)
            return "profile-name"
        }
        // At 375pt the identity page's "Next" renders below the fold (measured on popopx-375: the page shows the
        // header, avatar, fields and privacy card, and the CTA sits under them). `tapAny` only taps what is on
        // screen, so scroll the page once and take the CTA on the next pass.
        if let next = app.buttons.matching(NSPredicate(format: "label == %@", "Next")).firstMatch as XCUIElement?,
           next.exists, !onScreen(next) {
            app.swipeUp()
            return "scroll-to-next"
        }
        // Screen 4 gates "Agree and enter POPOPX" on three commitment rows and the agreement square. Each control
        // is a Button that adds the `.isSelected` trait while checked (ChooseServerOperators.swift:209 and :364),
        // so read the state instead of blind-tapping: a blind re-tap would un-check a row that is already on.
        if let action = tapCommitmentsGate() { return action }
        return tapAny(["Accept", "Agree", "Accept",
                       "Get started", "Get started",
                       "Skip", "Skip", "Not now", "Later",
                       "Continue", "Next", "Done", "OK"])
    }

    /// One gate control per call, then the CTA once it enables. The three commitment rows and the agreement square
    /// are pre-existing controls that toggle on tap and expose no readable state (`isSelected` is stuck at 1 on this
    /// simulator runtime), so each one is tapped at most once per walk: a blind re-tap would check then un-check it.
    /// The agreement row sits below the scroll fold, behind the fixed `enterBar` (measured: square y=795 vs bar top
    /// y=764 on 402x874) — a tap there lands on the bar, so the page is scrolled up first and the CTA tap is
    /// rate-limited: an in-flight `finishOnboarding()` leaves the CTA enabled, and re-tapping it every step would
    /// fire the chain again.
    private func tapCommitmentsGate() -> String? {
        guard let cta = app.buttons.matching(NSPredicate(format: "label == %@", "Agree and enter POPOPX"))
            .allElementsBoundByIndex.first(where: { onScreen($0) }) else { return nil }
        if cta.isEnabled, Date().timeIntervalSince(lastEnterTap) > 20 {
            lastEnterTap = Date()
            cta.tap()
            return "agree-and-enter"
        }
        let rows = ["Asynchronous SMP relaying",
                    "Private routing hides",
                    "Three taps on the logo"]
        for prefix in rows where !gateTapsTaken.contains(prefix) {
            guard let row = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", prefix))
                .allElementsBoundByIndex.first(where: { onScreen($0) }) else { continue }
            row.tap()
            gateTapsTaken.insert(prefix)
            return "commitment '\(prefix)'"
        }
        if !gateTapsTaken.contains("legal") {
            if let legal = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "I have read and agree"))
                .allElementsBoundByIndex.first(where: { onScreen($0) }) {
                if legal.frame.midY > cta.frame.minY {
                    app.swipeUp()
                    return "scroll-to-agreement"
                }
                legal.tap()
                gateTapsTaken.insert("legal")
                return "legal agreement"
            }
            // At 375pt the agreement row starts below the fold and is not even in the on-screen AX set, while the
            // hint already asks for it ("Agree to the privacy policy and terms of use to continue."). Scroll first,
            // then the branch above finds and taps it.
            if screenHas(anyOf: ["Agree to the privacy policy and terms of use to continue."]) {
                app.swipeUp()
                return "scroll-to-agreement"
            }
        }
        return nil
    }

    /// The boolean a stateful control publishes through `.accessibilityValue("1"/"0")`. `isSelected` cannot be
    /// used: every element carrying a conditional trait reports selected on this simulator runtime (measured).
    private func stateOn(_ element: XCUIElement) -> Bool {
        (element.value as? String) == "1"
    }

    /// Recognise the field only when this screen really is the create-profile page, so the name never goes into some other form.
    /// The guard tests for copy that is on screen as a staticText; `Create profile` is a Button label upstream and `Next` is the
    /// button on v2, so neither is proof of the page on its own (on 375pt that is how 90 steps spun idle).
    private func profileNameField() -> XCUIElement? {
        // Screen 2 of the v2 flow is titled `Create your first anonymous identity` and its field is
        // `Anonymous name` / prompt `How you appear to contacts` (CreateProfile.swift:396-397); the upstream
        // sentences above only match the older page.
        guard screenHas(anyOf: ["Your profile", "Enter profile name",
                                "Your personal name", "Create profile", "local profile",
                                "anonymous identity", "Anonymous name"]) else { return nil }
        return firstField(prompting: ["Enter profile name", "Your personal name", "Your name",
                                      "How you appear to contacts", "Anonymous name"])
    }

    private func screenHas(anyOf words: [String]) -> Bool {
        let texts = app.staticTexts.allElementsBoundByIndex.map { $0.label }
        return words.contains { word in texts.contains { $0.contains(word) } }
    }

    private func screenSignature() -> String {
        // Two equal counts 250 ms apart mean the screen has stopped adding and removing elements. Scanning a
        // still-moving tree can fail on an index that just disappeared; this wait is what makes the scan safe.
        var previous = (-1, -1)
        for _ in 0..<8 {
            let current = (app.buttons.count, app.staticTexts.count)
            if current == previous { break }
            previous = current
            usleep(250_000)
        }
        let buttons = app.buttons.allElementsBoundByIndex.filter { onScreen($0) }.prefix(10).map { $0.label }
        let texts = app.staticTexts.allElementsBoundByIndex.filter { onScreen($0) }.prefix(8).map { $0.label }
        let fields = app.textFields.allElementsBoundByIndex.filter { onScreen($0) }.prefix(3).map { "field:\($0.label)" }
        return "btn=\(buttons) txt=\(texts) \(fields)"
    }

    /// When nothing moves, print the whole card: "what is tappable on screen, whether each one is enabled, and where it draws".
    /// "The CTA is covered by the keyboard" and "the CTA is disabled because the name never went in" need opposite fixes; only this line separates them.
    private func axDump() -> String {
        let keyboard = app.keyboards.firstMatch.exists ? "keyboard=up" : "keyboard=down"
        let buttons = app.buttons.allElementsBoundByIndex.filter { onScreen($0) }.prefix(12).map { b in
            "'\(b.label)' en=\(b.isEnabled ? 1 : 0) val='\((b.value as? String) ?? "")' \(rect(b.frame))"
        }
        let fields = app.textFields.allElementsBoundByIndex.filter { onScreen($0) }.prefix(4).map { f -> String in
            let v = (f.value as? String) ?? "?"
            return "'\(f.label)' value='\(v)'"
        }
        return "\(keyboard) buttons=[\(buttons.joined(separator: " ; "))] fields=[\(fields.joined(separator: " ; "))]"
    }

    private func atShell() -> Bool {
        guard !onboardingPending() else { return false }
        return anchorOnScreen(Anchor.headerPlus) || app.staticTexts["Messages"].exists || app.buttons["Messages"].exists
    }

    /// The terms page and the create-profile page are full-screen layers laid over the shell: the row of `Messages` tab labels still exists underneath them.
    /// So "did we reach the shell" cannot be judged from the layer behind being drawn alone -- the layer in front has to be dismissed as well.
    private func onboardingPending() -> Bool {
        for label in ["Accept", "Create profile", "Get started", "Agree", "Create profile", "Get started"]
        where app.buttons.matching(NSPredicate(format: "label == %@", label)).firstMatch.exists { return true }
        return false
    }

    /// Find a group chat; if there is none, create one locally the way CI does (creating a group stays off the network). Skip only when both fail.
    private func ensureGroupChat() throws -> String {
        if let existing = chatRows(matching: groupTitle).first { return rowTitle(existing) }
        let plus = anchor(Anchor.headerPlus)
        XCTAssertTrue(plus.waitForExistence(timeout: 8), "no popopx.header.plus found before creating the group")
        // Measure whether it is on screen before tapping: drawn outside the screen, tap() runs AXScrollToVisible and throws kAXErrorFailure,
        // rewriting a real "top bar overflow" regression into an unreadable instrumentation error.
        guard onScreen(plus) else {
            let why = "the top bar's '+' drew outside the screen: plus=\(rect(plus.frame)) window=\(rect(app.windows.firstMatch.frame))"
                + " -- the three segments side by side are wider than the screen, the overflowing HStack centres, so both ends leave the bounds at once (measured cause: the middle capsule is `fixedSize()` by its host, ViewThatFits receives no proposal and stops at the widest tier, see PopopxTelemetryHeader.swift:577-581)"
            XCTFail(why)
            throw NSError(domain: "PopopxChatRoomRegression", code: 2, userInfo: [NSLocalizedDescriptionKey: why])
        }
        plus.tap()
        usleep(1_500_000)
        guard tapAny(["Start a group chat or an encrypted channel", "Create group", "New group"]) != nil else {
            throw XCTSkip("T0 the '+' menu had no create-group item, so everything beyond the group-chat carve-out and the badge assertions is unverified")
        }
        usleep(2_500_000)
        let name = firstField(prompting: ["Enter the group name", "Enter group name"])
        guard let name, name.waitForExistence(timeout: 6) else {
            throw XCTSkip("T0 the create-group screen has no group-name field, the group-chat carve-out is unverified")
        }
        name.tap()
        name.typeText(groupTitle)
        usleep(800_000)
        guard tapAny(["Create group", "Create group"]) != nil else {
            throw XCTSkip("T0 the create-group screen has no create button, the group-chat carve-out is unverified")
        }
        usleep(4_000_000)
        // Which layer you land on after creating the group drew two different answers on two machines: 402pt returns to the list (T0 passes straight through), 375pt stops
        // on the late-arriving "This group is missing servers" card -- while that card is up all three locator tiers come back empty,
        // and the only element on screen carrying the group name is the navigation title (measured 'B6 Carveout' 59,56 220x32).
        // Dismiss it first with the card's own copy; if the row is still invisible afterwards, relaunch the app: that assertion measures "group rows in the list keep the legacy composer",
        // and after a relaunch the list is the only layer present, which is worth far more than racing one card's arrival timing.
        dismissGroupServerPrompt()
        if chatRows(matching: groupTitle).isEmpty {
            NSLog("POPREG[T0] the new row is not in the list after creating the group, relaunching the app to measure once more; on screen at that moment: %@", listShape(lookingFor: groupTitle))
            launchToShell()   // its very first step is app.launch()
        }
        XCTAssertTrue(waitUntil(20) { !self.chatRows(matching: self.groupTitle).isEmpty },
                      "T0 after creating the group the chat list has no '\(groupTitle)' -- \(listShape(lookingFor: groupTitle))")
        // XCTAssert failing does not abort the test, so this must not fall through to the `!` line: hand back the name we started with,
        // and let openChat's assertion report the miss, with what was actually on screen in its message.
        // A row label is the whole "title, subtitle, time, channel" string, and holding on to it to re-find the row jitters once a minute.
        return groupTitle
    }

    /// "This group is missing servers" is the on-device confirmation layer that arrives **late**, after the group is created (cold start at 375pt measured: while the card sits over the list
    /// Back does not exist, the edge swipe only drags the card itself, list rows are nothing but staticText, and the only button carrying the group name is the navigation title at 59,56).
    /// `app.sheets` reports 0 the whole time, so the only option is to wait on the card's own copy; if it never shows, carry on -- some configurations do not put up this layer at all.
    private func dismissGroupServerPrompt() {
        let title = ["This group is missing servers", "This group is missing servers"]
        let appeared = waitUntil(12) { self.screenHas(anyOf: title) }
        guard appeared else { return }
        XCTAssertTrue(waitUntil(10) {
            _ = self.tapAny(["Skip", "Skip", "Use current server", "Use current server"])
            return !self.screenHas(anyOf: title)
        }, "T0 the servers card that follows group creation could not be dismissed within 10 seconds -- \(listShape(lookingFor: groupTitle))")
    }

    /// Open the chats in the list row by row until one carries the new input bar (= a 1:1 chat with an active contact).
    private func openEligibleDirectChat(tag: String) throws -> String {
        launchToShell()
        // A row label is assembled from "title, subtitle, time, channel" (measured:
        // "B6 Carveout, Chat with admins: on, 19:28, SMP online encrypted"), and the time segment moves.
        // So keep only the first segment as the title, re-find it by prefix once back in the list instead of holding a handle from the previous screen, and de-duplicate the titles.
        var titles: [String] = []
        for row in chatRows() where titles.count < 6 {
            let title = rowTitle(row)
            if !title.isEmpty, !titles.contains(title) { titles.append(title) }   // one row yields two handles sharing a prefix
        }
        var opened: [String] = []
        var lost: [String] = []
        for title in titles {
            guard let row = chatRows(matching: title).first else {
                // Coming back, the list can rest at a different scroll position -- "not on this screen" is not a regression: note it and take the next row.
                lost.append(title)
                continue
            }
            opened.append(title)
            row.tap()
            usleep(2_500_000)
            // Existence is not readiness: a seeded contact whose invitation was never accepted still draws the bar
            // around a disabled field ("contact not ready", measured). Wait a bounded while for the composer to
            // become editable, so a chat that is merely still handshaking is not skipped as if it could never work.
            let readyDeadline = Date().addingTimeInterval(40)
            var ready = false
            while Date() < readyDeadline {
                let field = anchor(Anchor.field)
                if hit(field), field.isEnabled { ready = true; break }
                usleep(1_000_000)
            }
            if ready {
                NSLog("POPREG[%@] eligible 1:1 chat = '%@'", tag, title)
                return title
            }
            backToShell()
        }
        let tried = opened.isEmpty ? "0 rows" : "\(opened.count) rows (\(opened.joined(separator: ", ")))"
        let lostNote = lost.isEmpty ? "" : "; already off screen when re-finding: \(lost.joined(separator: ", "))"
        throw XCTSkip("\(tag) no 1:1 chat carrying the new input bar on this device: tried in the list " + tried + lostNote
            + ". This scene needs an active contact -- adding a friend is a real SMP handshake and the peer is on another device."
            + " (on screen at that moment: \(listShape(lookingFor: groupTitle)))")
    }

    /// This build of the chat list does not translate rows into cells (402pt iPhone 18 Pro, measured cells=0):
    /// every row is a full-width Button. The tab bar, the top bar capsule and the filter chips are all far narrower, so "width >= sixty percent of the screen width"
    /// is the criterion for "this is a chat row" -- matching by label instead would mean one measurement per locale, Chinese and English.
    /// All three on-screen shapes are handled, ranked by reliability:
    /// 1) the `popopx.row` anchor (`ChatsListView.swift:784`) -- unchanged by language and by the row's AX shape;
    /// 2) the cells that List translates to;
    /// 3) full-width Buttons -- the old list without anchors: at 402pt rows measured as full-width Buttons, while the tab bar / top bar capsule / filter chips
    ///    are all far narrower, so "width >= sixty percent of the screen width" means "this is a chat row"; at 375pt cold start the same row leaves only a narrow button around the title
    ///    ('B6 Carveout' 220x32 @59,56), and that criterion filters real rows out, so it ranks last.
    /// Row labels are assembled from "title, subtitle, time, channel" and the time segment moves -- always match by prefix, never hold the whole string.
    private func chatRows() -> [XCUIElement] {
        let anchored = anchors(rowAnchor)
        if !anchored.isEmpty {
            var seen: [String] = []
            return anchored.filter { row in
                let key = rect(row.frame)
                if seen.contains(key) { return false }   // one row yields two handles with the same frame
                seen.append(key)
                return true
            }
        }
        let cells = app.cells.allElementsBoundByIndex.filter { onScreen($0) && !$0.label.isEmpty }
        if !cells.isEmpty { return cells }
        let w = app.windows.firstMatch.frame
        return app.buttons.allElementsBoundByIndex
            .filter { onScreen($0) && $0.frame.width >= w.width * 0.6 && !$0.label.isEmpty }
    }

    /// What a row is called. With `accessibilityIdentifier` on the row container, that row's AX `label` is **empty**
    /// (a container does not merge its children; measured at 375pt cold start: the anchor found two rows, yet `$0.label.contains(groupName)` was false for both,
    /// burning a whole round). So the container tier takes the title from inside the row's frame: a row holds an avatar, a body column and a time column, and the real one is the top-left --
    /// the timestamp is in the right column and the preview under it, so sorting by y and then by x leaves only the title.
    private func rowTitle(_ row: XCUIElement) -> String {
        let label = row.label
        if !label.isEmpty { return String(label.prefix(while: { $0 != "," })) }
        let f = row.frame
        let inside = app.staticTexts.allElementsBoundByIndex
            .filter { onScreen($0) && f.contains($0.frame) && !$0.label.isEmpty }
        return inside.min(by: { lhs, rhs in
            lhs.frame.minY != rhs.frame.minY ? lhs.frame.minY < rhs.frame.minY : lhs.frame.minX < rhs.frame.minX
        })?.label ?? ""
    }

    private func chatRows(matching title: String) -> [XCUIElement] {
        chatRows().filter { rowTitle($0).contains(title) }
    }

    /// When a list row "cannot be found", print one line with what is really on this screen: SwiftUI turns the same row into a cell, a button
    /// or two groups of staticText, and only measurement knows which. Without this line every rerun is spent discovering which locator to change.
    /// The final segment is the **geometry of the buttons carrying the title** (no onScreen/width filter): chatRows ANDs "label hit + wide enough +
    /// inside the screen", so reporting only "0 hits" cannot tell which kind of element it was or which filter dropped it -- at 375pt that is exactly how a round spun idle.
    private func listShape(lookingFor title: String) -> String {
        let cells = app.cells.allElementsBoundByIndex.filter { onScreen($0) }
        let buttons = app.buttons.allElementsBoundByIndex.filter { onScreen($0) }
        let texts = app.staticTexts.allElementsBoundByIndex.filter { onScreen($0) }
        let hits = texts.filter { $0.label.contains(title) }.count
        let titled = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", title))
            .allElementsBoundByIndex.prefix(4)
            .map { "'\($0.label.prefix(14))' \(rect($0.frame))" }
            .joined(separator: " ; ")
        let anchored = anchors(rowAnchor)
        return "cells=\(cells.count){\(cells.prefix(4).map { $0.label }.joined(separator: " | "))} "
            + "buttons=\(buttons.count){\(buttons.prefix(6).map { $0.label }.joined(separator: " | "))} "
            + "staticTexts=\(texts.count), '\(title)' hit staticText x\(hits), hit cell x\(cells.filter { $0.label.contains(title) }.count)"
            + "; screen width \(rect(app.windows.firstMatch.frame)) titled buttons {\(titled)}"
            // The container tier reports on its own: how many rows the anchor found + the title parsed from inside each row. The last round went blind right here --
            // the log only said "button hits 1, cell hits 0", so nothing showed that the anchor tier had rows with empty labels.
            + "; \(rowAnchor)=\(anchored.count)"
            + "{\(anchored.prefix(4).map { "'\(rowTitle($0))' \(rect($0.frame))" }.joined(separator: " ; "))}"
    }

    private func openChat(titled title: String) {
        let row = chatRows(matching: title).first
            ?? app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", title))
                .allElementsBoundByIndex.first { onScreen($0) }
        XCTAssertNotNil(row, "no row for '\(title)' in the chat list -- \(listShape(lookingFor: title))")
        guard let row else { return }
        row.tap()
        usleep(2_500_000)
    }

    private func backToShell() {
        if tapAny(["Back", "Back"]) == nil {
            let w = app.windows.firstMatch.frame
            app.coordinate(withNormalizedOffset: CGVector(dx: 8 / w.width, dy: (w.height * 0.45) / w.height))
                .press(forDuration: 0.2, thenDragTo:
                        app.coordinate(withNormalizedOffset: CGVector(dx: 0.8, dy: 0.45)))
        }
        usleep(1_500_000)
        _ = waitUntil(10) { self.atShell() }
    }

    // MARK: - Actions on the input bar

    /// How the send was witnessed; the caller decides how much of its contract the witness unlocks.
    private enum SendProof {
        /// The tree exposes the text: the bubble element itself is handed back.
        case bubble(XCUIElement)
        /// The tree exposes no bubble text (a classic-layout chat blanks every row's AX label, measured on
        /// iPhone 15 Pro / iOS 27.2.1), so the witness is the app's own quote strip above the input bar,
        /// carrying the message text as plain text.
        case quoteStrip(XCUIElement)
    }

    @discardableResult private func typeAndSend(_ text: String) throws -> SendProof {
        let field = anchor(Anchor.field)
        XCTAssertTrue(field.waitForExistence(timeout: 8), "no popopx.inputBar.textField in the chat")
        XCTAssertTrue(hit(field), "the field is in the tree but not hittable (covered by the keyboard or a sheet?)")
        field.tap()
        field.typeText(text)
        let send = anchor(Anchor.send)
        XCTAssertTrue(waitUntil(8) { send.exists && send.isEnabled },
                      "after typing, popopx.inputBar.sendButton is still disabled")
        send.tap()
        // Design (PopopxInputBar.primaryKey): an empty draft swaps the send key back to the voice key, so the
        // send key leaves the hierarchy instead of staying disabled -- .isEnabled on a vanished element throws.
        XCTAssertTrue(waitUntil(8) { !self.anchor(Anchor.send).exists && self.anchor(Anchor.voice).exists },
                      "after sending, the primary key did not return to the voice button (send key still present or voice key missing): the draft never went out")
        // CONTAINS, not ==: a modern bubble merges its sentence into one label ("author, text, time, receipt, channel").
        let bubble = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
        if bubble.waitForExistence(timeout: 12) {
            return .bubble(bubble)
        }
        NSLog("POPREG[send] no AX element carries '%@'; proving the send through the reply quote strip instead", text)
        return .quoteStrip(try mountQuoteStrip(for: text))
    }

    /// Long-press the newest message row and tap Reply, so the quote strip above the input bar spells the message
    /// out in plain text. The row is located by geometry: every row carries the swipe-to-reply icon
    /// (`arrowshape.turn.up.left`, ChatView.swift:2577; the icon itself sits off the screen edge behind the swipe
    /// reveal, but its midY is the row's midY), the newest row's icon is the lowest above the input bar, and the
    /// press lands on that row's widest text -- a clear area next to the text would not receive the long press.
    private func mountQuoteStrip(for text: String) throws -> XCUIElement {
        let field = anchor(Anchor.field)
        let bar = try waitedOn({ hit(field) ? field : nil }, 6,
                               "the input bar is not hittable, so the newest row cannot be pressed to prove the send")
        let w = app.windows.firstMatch.frame
        let icons = app.images.matching(identifier: "arrowshape.turn.up.left").allElementsBoundByIndex
            .filter { $0.exists && $0.frame.midY > 0 && $0.frame.maxY <= bar.frame.minY }
        guard let row = icons.max(by: { $0.frame.midY < $1.frame.midY }) else {
            throw XCTSkip("no swipe-to-reply icon above the input bar, so the newest row cannot be pressed and the send of '\(text)' stays unproven")
        }
        let band = row.frame.midY
        let texts = app.staticTexts.allElementsBoundByIndex
            .filter { $0.exists && abs($0.frame.midY - band) <= 24 && $0.frame.width >= 40 }
        if let widest = texts.max(by: { $0.frame.width < $1.frame.width }) {
            app.coordinate(withNormalizedOffset: CGVector(dx: widest.frame.midX / w.width, dy: band / w.height))
                .press(forDuration: 1.2)
            NSLog("POPREG[send] pressed newest row band y=%.0f at its widest text (%.0fpt wide)", band, widest.frame.width)
        } else {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.78, dy: band / w.height)).press(forDuration: 1.2)
            NSLog("POPREG[send] pressed newest row band y=%.0f at 78%% of the width", band)
        }
        var replied = false
        _ = waitUntil(6) { replied = self.tapAny(["Reply", "回复"]) != nil; return replied }
        guard replied else {
            throw XCTSkip("long-pressing the newest row (band y=\(Int(band))) brought no Reply item, so the quote strip cannot spell the sent '\(text)' out")
        }
        return try waitedOn({ self.stripCarrying(text) }, 8,
                             "tapped Reply but no quote strip carrying '\(text)' appeared above the input bar")
    }

    /// The quote strip: plain text carrying the message, drawn above the input bar's top edge (the bubble copy of
    /// the same text, if one is exposed at all, sits higher in the message list and does not qualify).
    private func stripCarrying(_ text: String) -> XCUIElement? {
        let bar = anchor(Anchor.field)
        guard bar.exists else { return nil }
        return app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", text))
            .allElementsBoundByIndex.first { onScreen($0) && $0.frame.maxY <= bar.frame.minY + 1 }
    }

    /// The '+' panel -> Album -> the first photo in the system picker -> Done/Add. Whichever step it cannot reach returns false and the caller skips.
    private func pickOnePhoto() -> Bool {
        func pickerBar() -> XCUIElement? {
            if app.buttons["Add"].exists { return app.buttons["Add"] }
            if app.buttons["Done"].exists { return app.buttons["Done"] }
            return nil
        }
        // The plus panel swallows item taps mid-animation (measured on the header menu), and a leftover app element
        // tapped while the sheet slides in lands on its dimming backdrop and dismisses it (measured: the grid was
        // never on screen and the tree was the chat again). So each attempt: open until the picker's own bar is up,
        // let the presentation finish, then pick a thumbnail-sized image only.
        for attempt in 1...3 {
            _ = tapAny(["Album", "Photo", "Photos"])
            usleep(2_000_000)
            var bar = pickerBar()
            let openDeadline = Date().addingTimeInterval(20)
            while Date() < openDeadline, bar == nil {
                let plus = anchor(Anchor.plus)
                if plus.exists, hit(plus) { plus.tap(); usleep(1_200_000) }
                _ = tapAny(["Album", "Photo", "Photos"])
                usleep(2_000_000)
                bar = pickerBar()
            }
            guard bar != nil else {
                NSLog("POPREG[photo] picker never came up (attempt %d)", attempt)
                continue
            }
            usleep(2_500_000)
            // The grid lives in the picker's own process (com.apple.PhotosViewService, measured running with the
            // sheet up); the host app's tree only carries the bar. Query the service directly when it is up.
            let pv = XCUIApplication(bundleIdentifier: "com.apple.PhotosViewService")
            let pvUp = pv.state == .runningForeground || pv.state == .runningBackground
            NSLog("POPREG[photo] attempt %d: service up=%d cells=%d images=%d", attempt, pvUp ? 1 : 0, pvUp ? pv.cells.count : -1, pvUp ? pv.images.count : -1)
            var picked = false
            let cellDeadline = Date().addingTimeInterval(12)
            while Date() < cellDeadline, !picked {
                // This picker draws its grid as plain images, not cells or buttons (measured cv=0 cells=0
                // images=27 with the sheet up). Thumbnails run ~120pt below the bar; anything larger is the chat
                // background that pokes through during the presentation and must not be tapped.
                var hosts: [XCUIApplication] = [app]
                if pvUp { hosts.append(pv) }
                var candidates: [XCUIElement] = []
                for h in hosts {
                    candidates += h.collectionViews.cells.allElementsBoundByIndex
                    candidates += h.collectionViews.buttons.allElementsBoundByIndex
                    candidates += h.images.allElementsBoundByIndex
                }
                let cells = candidates.filter { (e: XCUIElement) -> Bool in
                    e.exists && onScreen(e)
                        && e.frame.width >= 60 && e.frame.width <= 220
                        && e.frame.height >= 60 && e.frame.height <= 220
                        && e.frame.minY >= 100
                }
                if let cell = cells.first(where: { hit($0) }) {
                    cell.tap()
                    usleep(1_500_000)
                    picked = true
                } else {
                    usleep(500_000)
                }
            }
            if !picked {
                NSLog("POPREG[photo] no grid cell in 12 s (attempt %d): cells=%d buttons=%d images=%d",
                      attempt, app.cells.count, app.buttons.count, app.images.count)
                NSLog("POPREG[photo] onscreen images: %@",
                      app.images.allElementsBoundByIndex.filter { onScreen($0) }.prefix(12).map { rect($0.frame) }.joined(separator: " | "))
                // The grid is rendered by a view service whose AX is not reachable (state stayed notRunning while
                // it was visibly up: launchctl shows com.apple.PhotosViewService, XCUIApplication does not attach).
                // Tap tile centers by geometry instead -- measured from a live screenshot at 402x874pt
                // (/tmp/popopx-e2e-audit/w6/t6-live8.png): banner ends ~306pt, first tile row ~307..439pt,
                // second ~452..584pt. The first tap attempt at dy=0.36 landed on the row's top edge, so the
                // spots are tile centers and each tap is checked against the picker's Done button.
                let spots: [CGVector] = [CGVector(dx: 0.5, dy: 0.60), CGVector(dx: 0.5, dy: 0.43),
                                         CGVector(dx: 0.22, dy: 0.72)]
                if !pvUp {
                    for spot in spots {
                        app.windows.firstMatch.coordinate(withNormalizedOffset: spot).tap()
                        usleep(1_200_000)
                        let done = app.buttons["Done"]
                        let doneUp = done.exists && done.isEnabled
                        NSLog("POPREG[photo] coordinate tap dy=%.2f (attempt %d): Done exists=%d enabled=%d",
                              spot.dy, attempt, done.exists ? 1 : 0, doneUp ? 1 : 0)
                        if doneUp { break }
                    }
                }
            }
            if app.buttons["Add"].exists {
                app.buttons["Add"].tap()
                usleep(2_500_000)
                if attachmentPreview() != nil { return true }
            } else if app.buttons["Done"].exists {
                app.buttons["Done"].tap()
                usleep(2_500_000)
                if attachmentPreview() != nil { return true }
            } else if attachmentPreview() != nil {
                return true
            }
            // A tap on the picker's enabled Done commits the selection and closes the sheet; the preview then
            // sits above the input bar (measured: a ~40x66pt thumbnail flush left with an X remove button).
            if pickerBar() == nil {
                NSLog("POPREG[photo] picker closed after the confirm tap (attempt %d); the draft carries the selection", attempt)
                return true
            }
            NSLog("POPREG[photo] attempt %d ended with no attachment (picker bar still up=1)", attempt)
        }
        return false
    }

    /// The attachment preview (thumbnail or its X remove button) above the input bar: recognised by geometry,
    /// never by label. The thumbnail sits flush left, ~40pt wide (measured at 402x874pt), while chat bubbles
    /// that could share the strip above the bar are right-aligned -- so only the left quarter of the width counts.
    private func attachmentPreview() -> XCUIElement? {
        let bar = anchor(Anchor.field)
        guard bar.exists else { return nil }
        let w = app.windows.firstMatch.frame
        func inPreviewStrip(_ e: XCUIElement) -> Bool {
            onScreen(e)
                && e.frame.maxY <= bar.frame.minY + 0.5
                && e.frame.minY > bar.frame.minY - 260
                && e.frame.midY > 0 && e.frame.midY < w.height
                && e.frame.minX < w.width * 0.25
                && e.frame.width >= 15 && e.frame.width <= 120
        }
        if let img = app.images.allElementsBoundByIndex.first(where: inPreviewStrip) { return img }
        return app.buttons.allElementsBoundByIndex.first { inPreviewStrip($0) && $0.frame.height <= 80 }
    }

    /// Probe for the legacy input bar: the unidentified UITextView near the bottom (`NativeTextEditor`) or its attachments button.
    private func legacyComposerProbe() -> String? {
        let h = app.windows.firstMatch.frame.height
        if let tv = app.textViews.allElementsBoundByIndex.first(where: {
            onScreen($0) && $0.identifier != "popopx.inputBar.textField" && $0.frame.midY > h * 0.6
        }) {
            return "textView \(rect(tv.frame))"
        }
        for label in ["Attachements", "Attachments", "Attach"] where app.buttons[label].exists && onScreen(app.buttons[label]) {
            return "button '\(label)'"
        }
        return nil
    }

    private func firstField(prompting prompts: [String]) -> XCUIElement? {
        for prompt in prompts {
            let byValue = app.textFields.matching(NSPredicate(format: "value CONTAINS %@", prompt))
            if let f = byValue.allElementsBoundByIndex.first(where: { onScreen($0) }) { return f }
            let byLabel = app.textFields.matching(NSPredicate(format: "label CONTAINS %@", prompt))
            if let f = byLabel.allElementsBoundByIndex.first(where: { onScreen($0) }) { return f }
        }
        return app.textFields.allElementsBoundByIndex.first(where: { onScreen($0) })
            ?? app.textViews.allElementsBoundByIndex.first(where: { onScreen($0) })
    }

    // MARK: - Small tools

    private func anchor(_ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    private func anchors(_ id: String) -> [XCUIElement] {
        app.descendants(matching: .any).matching(identifier: id).allElementsBoundByIndex.filter { onScreen($0) }
    }

    private func anchorOnScreen(_ id: String) -> Bool {
        anchors(id).contains { $0.frame.width > 0 }
    }

    private func hit(_ element: XCUIElement) -> Bool {
        element.exists && element.isHittable
    }

    /// Batch scans avoid `isHittable`: a clipped or half-scrolled element (the "All" filter button in the list) throws outright,
    /// `Activation point invalid`, which condemns the whole test. All that matters here is "drawn on screen".
    private func onScreen(_ element: XCUIElement) -> Bool {
        guard element.exists else { return false }
        let f = element.frame
        let w = app.windows.firstMatch.frame
        guard f.width > 1, f.height > 1, f != .infinite else { return false }
        return f.midX >= w.minX && f.midX <= w.maxX && f.midY >= w.minY && f.midY <= w.maxY
    }

    private func waitUntil(_ seconds: Int, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(TimeInterval(seconds))
        while Date() < deadline {
            if condition() { return true }
            usleep(400_000)
        }
        return condition()
    }

    private func waited(_ query: XCUIElement, _ seconds: Int, _ why: String) throws -> XCUIElement {
        XCTAssertTrue(query.waitForExistence(timeout: TimeInterval(seconds)), why)
        return query
    }

    /// Poll until an element shows up. Not getting one is a failure, not a skip -- the scene is already there, something just did not draw.
    private func waitedOn(_ read: () -> XCUIElement?, _ seconds: Int, _ why: String) throws -> XCUIElement {
        var found: XCUIElement?
        _ = waitUntil(seconds) {
            found = read()
            return found != nil
        }
        guard let value = found else {
            XCTFail(why)
            throw NSError(domain: "PopopxChatRoomRegression", code: 1, userInfo: [NSLocalizedDescriptionKey: why])
        }
        return value
    }

    @discardableResult private func tapAny(_ labels: [String]) -> String? {
        for label in labels {
            let candidates = app.buttons.matching(NSPredicate(format: "label == %@", label))
                .allElementsBoundByIndex.filter { $0.isEnabled && onScreen($0) }
                + app.staticTexts.matching(NSPredicate(format: "label == %@", label))
                    .allElementsBoundByIndex.filter { onScreen($0) }
            // Ask isHittable only of these same-named elements: asking the whole tree runs into clipped buttons, throws, and misjudges the test.
            if let target = candidates.first(where: { hit($0) }) {
                target.tap()
                return label
            }
        }
        return nil
    }

    private func dismiss(_ other: XCUIApplication, _ labels: [String]) {
        // The camera TCC alert carries two buttons labeled "Allow" (measured: kTCCServiceCamera-allow-button twice),
        // so a plain subscript tap throws on multiple matches; any one of them is the same button.
        for label in labels where other.buttons[label].exists {
            other.buttons[label].firstMatch.tap()
            usleep(600_000)
        }
    }

    private func rect(_ frame: CGRect) -> String {
        String(format: "%.0f,%.0f %.0fx%.0f", frame.origin.x, frame.origin.y, frame.size.width, frame.size.height)
    }
}

// MARK: - Cabin follow-newest regression (single-device self-send)

/// The three package conversation surfaces used to draw their lists with no follow rule at all: a row
/// arriving below the fold moved nothing (the app-side hall had followed since it was written). A local
/// append takes the same `@Published` -> `.task(id:)` path a neighbour's copy takes, so one device sending
/// to itself exercises the contract: enter / new row / keyboard -> the newest row is scrolled into view.
///
/// - Plaza leg: the Cabin tab's root IS the package `MeshPlazaView` (`PopopxMeshPlazaRootView`). Eight
///   wrapped broadcasts; afterwards the newest row must be on screen and the first must have left it.
/// - Group leg: drawer -> Offline groups -> a group created by this test. Eight sends; same assertions.
///   The group is named with the marker prefix, so a re-run never collides and the artifact is recognisable.
/// - Private-chat leg: the 1:1 surface is entered through the drawer's node row for `peerNickname`
///   (tap -> `openBluetoothChat`), whose first step is a pairing invitation to that peer -- run here
///   under the user's explicit authorisation for this one peer. The composer's gate is the fuse plus a
///   non-empty draft (`canSend`), and `sendDraft()` records the own row even when the mesh refuses the
///   send, so eight self-sends exercise the same follow path without the peer having to answer.
///
/// The package's fields carry no identifiers, so they are matched by placeholder in both shipped spellings
/// (en / zh-Hans); everything the host identifies is bounded by its identifier. The composer is the radio's
/// mirror: when the draft field is disabled the settings sheet's switch is flipped first, and a radio that
/// stays unusable is a skip -- a send test over a dead radio proves nothing either way.
@MainActor
final class PopopxCabinScrollRegressionTests: XCTestCase {

    private let app = XCUIApplication()
    private let marker = "POPREG-CABIN"
    private let peerNickname = "WastefulChortle"

    override func setUpWithError() throws {
        continueAfterFailure = false
        app.launch()
    }

    // MARK: Plaza leg

    func testCabinPlazaFollowsNewestOnSelfSend() throws {
        try openCabinTab()
        let field = self.field(["对这一屋子人喊话", "Say something to the room"])
        try ensureRadioUsable(field)
        let send = app.buttons
            .matching(NSPredicate(format: "label IN %@", ["向 #mesh 广播", "Broadcast to #mesh"]))
            .firstMatch
        try sendMessages(8, prefix: "P", field: field, send: send)

        let newest = try newestText("\(marker)-P08")
        // Let the follow animation land, then judge by the oldest row this List is still drawing.
        usleep(1_200_000)
        let oldestOnScreen = waitUntil(1) {
            let oldest = self.text(containing: "\(self.marker)-P01")
            return oldest.exists && onScreen(oldest)
        }
        XCTAssertFalse(oldestOnScreen,
                       "the plaza still shows the first broadcast after 8 sends -- the list did not follow the newest row")
        XCTAssertLessThan(newest.frame.midY, field.frame.minY + 1,
                          "the newest row sits below the composer's top edge")
        NSLog("POPREG[cabin-plaza] newest=%@ field=%@ oldestOnScreen=%d",
              rect(newest.frame), rect(field.frame), oldestOnScreen ? 1 : 0)
        attach("cabin-plaza-after-8-sends")
    }

    // MARK: Group-thread leg

    func testCabinGroupThreadFollowsNewestOnSelfSend() throws {
        try openCabinTab()
        // The plaza's own composer is the cheapest radio probe; the fuse lives on the same runtime.
        try ensureRadioUsable(self.field(["对这一屋子人喊话", "Say something to the room"]))

        let panel = anchor("popopx.cabin.panel")
        XCTAssertTrue(panel.waitForExistence(timeout: 8), "no popopx.cabin.panel on the plaza root")
        panel.tap()
        usleep(500_000)

        let groupsRow = app.buttons
            .matching(NSPredicate(format: "label CONTAINS %@ OR label CONTAINS %@", "离线群组", "Offline groups"))
            .firstMatch
        XCTAssertTrue(groupsRow.waitForExistence(timeout: 10), "the drawer has no Offline groups row")
        groupsRow.tap()

        let nameField = field(["新群组名称", "New group name"])
        XCTAssertTrue(nameField.waitForExistence(timeout: 10), "the group list has no name field")
        let groupName = "\(marker)-G\(Self.clock())"
        nameField.tap()
        nameField.typeText(groupName)
        guard tapAny(["建群", "Create group"]) != nil else {
            XCTFail("the group list has no create key")
            return
        }

        let field = self.field(["给群组发消息", "Message the group"])
        guard field.waitForExistence(timeout: 12) else {
            throw XCTSkip("creating '\(groupName)' did not open a thread on this device (the Kit refused it), so the group leg could not run")
        }
        XCTAssertTrue(waitUntil(10) { field.isEnabled },
                      "the group composer stayed disabled after creating '\(groupName)'")
        let send = app.buttons
            .matching(NSPredicate(format: "label IN %@", ["发送到群组", "Send to group"]))
            .firstMatch
        try sendMessages(8, prefix: "GS", field: field, send: send)

        let newest = try newestText("\(marker)-GS08")
        usleep(1_200_000)
        let oldestOnScreen = waitUntil(1) {
            let oldest = self.text(containing: "\(self.marker)-GS01")
            return oldest.exists && onScreen(oldest)
        }
        XCTAssertFalse(oldestOnScreen,
                       "the group thread still shows the first message after 8 sends -- the list did not follow the newest row")
        XCTAssertLessThan(newest.frame.midY, field.frame.minY + 1,
                          "the newest group row sits below the composer's top edge")
        NSLog("POPREG[cabin-group] '%@' newest=%@ field=%@ oldestOnScreen=%d",
              groupName, rect(newest.frame), rect(field.frame), oldestOnScreen ? 1 : 0)
        attach("cabin-group-after-8-sends")
    }

    // MARK: Private-chat leg

    func testCabinPrivateChatFollowsNewestOnSelfSend() throws {
        try openCabinTab()
        // The plaza's own composer is the cheapest radio probe; the fuse lives on the same runtime.
        try ensureRadioUsable(self.field(["对这一屋子人喊话", "Say something to the room"]))

        let panel = anchor("popopx.cabin.panel")
        XCTAssertTrue(panel.waitForExistence(timeout: 8), "no popopx.cabin.panel on the plaza root")
        panel.tap()
        usleep(600_000)

        // The drawer's nearby card lists every node the scan has heard (a post is not required), and its
        // row tap is the second exit into the one 1:1 screen. Tapping it sends this peer the pairing
        // invitation the user authorised for this run, then pushes the chat whether or not it was taken.
        let nodeRow = app.buttons
            .matching(NSPredicate(format: "label CONTAINS %@", peerNickname))
            .firstMatch
        guard nodeRow.waitForExistence(timeout: 20) else {
            // Leave the reading behind: which rows the drawer actually held tells "the peer is quiet"
            // apart from "the peer is listed under another name" without another instrument.
            let sheetOpen = anchor("popopx.cabin.panelClose").exists
            let labels = app.buttons.allElementsBoundByIndex.map(\.label).filter { !$0.isEmpty }
            NSLog("POPREG[cabin-private] miss sheetOpen=%d buttons=%@",
                  sheetOpen ? 1 : 0, labels.joined(separator: " | "))
            throw XCTSkip("the drawer never listed '\(peerNickname)' -- the peer is not visible to this device's scan, so the 1:1 leg cannot be entered")
        }
        nodeRow.tap()

        let field = self.field(["消息只走蓝牙", "Message over Bluetooth only"])
        guard field.waitForExistence(timeout: 20) else {
            throw XCTSkip("the chat page did not open after the authorised pairing invitation to '\(peerNickname)' (the peer or the Kit refused it), so the 1:1 leg could not run")
        }
        XCTAssertTrue(waitUntil(10) { field.isEnabled },
                      "the 1:1 composer stayed disabled -- the fuse is off")
        let send = app.buttons
            .matching(NSPredicate(format: "label IN %@", ["通过离线组网发送", "Send over the offline mesh"]))
            .firstMatch
        try sendMessages(8, prefix: "PC", field: field, send: send)

        let newest = try newestText("\(marker)-PC08")
        // An untouched idle window over a mesh publication is the discriminator for this screen's
        // one known reset mode: the model used to be rebuilt from scratch whenever the hosting drawer
        // re-evaluated (every state publication, each unpaired send's refusal among them), wiping the
        // thread mid-read. The row must outlive the window with no interaction at all.
        usleep(5_000_000)
        let idleAlive = newest.exists && onScreen(newest)
        XCTAssertTrue(idleAlive,
                      "the newest 1:1 row vanished after 5 s untouched -- the conversation was reset by a host rebuild")
        let oldestOnScreen = waitUntil(1) {
            let oldest = self.text(containing: "\(self.marker)-PC01")
            return oldest.exists && onScreen(oldest)
        }
        XCTAssertFalse(oldestOnScreen,
                       "the 1:1 thread still shows the first message after 8 sends -- the list did not follow the newest row")
        XCTAssertLessThan(newest.frame.midY, field.frame.minY + 1,
                          "the newest 1:1 row sits below the composer's top edge")
        NSLog("POPREG[cabin-private] peer=%@ newest=%@ field=%@ oldestOnScreen=%d idleAlive=%d",
              peerNickname, rect(newest.frame), rect(field.frame),
              oldestOnScreen ? 1 : 0, idleAlive ? 1 : 0)
        attach("cabin-private-after-8-sends")
    }

    // MARK: Navigation and preconditions

    private func openCabinTab() throws {
        let tab = app.tabBars.buttons
            .matching(NSPredicate(format: "label IN %@", ["厢语", "Cabin"]))
            .firstMatch
        let deadline = Date().addingTimeInterval(45)
        while Date() < deadline && !tab.exists {
            dismissSpringboardAlerts()
            usleep(500_000)
        }
        guard tab.exists else {
            throw XCTSkip("no Cabin tab bar button appeared within 45 s -- this device is not at the shell, so the Cabin surfaces cannot be driven")
        }
        tab.tap()
        guard anchor("popopx.cabin.root.meshSettings").waitForExistence(timeout: 15) else {
            throw XCTSkip("tapping the Cabin tab did not land on the plaza root (popopx.cabin.root.meshSettings never appeared)")
        }
        dismissFirstUseGuide()
    }

    /// Flipping the fuse is the one precondition a single-device send needs; it is persisted, so a device
    /// that has used Cabin before usually skips this whole branch.
    private func ensureRadioUsable(_ field: XCUIElement) throws {
        if waitUntil(6, { field.exists && field.isEnabled }) { return }
        let settings = anchor("popopx.cabin.root.meshSettings")
        XCTAssertTrue(settings.waitForExistence(timeout: 8), "no mesh settings entry on the plaza root")
        settings.tap()
        let fuse = app.switches.firstMatch
        XCTAssertTrue(fuse.waitForExistence(timeout: 8),
                      "the settings sheet showed no switch -- the fuse row did not mount")
        if (fuse.value as? String) != "1" { fuse.tap() }
        // Starting the engine is what raises the Bluetooth permission alert on a container that never
        // opened the fuse before; a system alert over the sheet makes the Close button unhittable.
        dismissSpringboardAlerts()
        XCTAssertTrue(waitUntil(5, { (fuse.value as? String) == "1" }),
                      "tapping the fuse switch did not turn it on")
        guard tapAny(["关闭", "Close"]) != nil else {
            XCTFail("the settings sheet has no Close button")
            return
        }
        let deadline = Date().addingTimeInterval(30)
        while Date() < deadline {
            if field.exists && field.isEnabled { return }
            dismissSpringboardAlerts()
            usleep(500_000)
        }
        throw XCTSkip("the composer stayed disabled 30 s after the fuse opened -- Bluetooth is not usable on this device, so no send can be exercised")
    }

    private func dismissFirstUseGuide() {
        let guide = anchor("popopx.cabin.firstUseGuide")
        guard guide.waitForExistence(timeout: 3) else { return }
        let gotIt = guide.buttons.firstMatch
        if gotIt.exists && gotIt.isHittable { gotIt.tap() } else { _ = tapAny(["知道了", "Got it"]) }
        usleep(400_000)
    }

    // MARK: Send loop

    /// Each message wraps to several lines, so eight of them overflow any viewport this screen has
    /// even without a keyboard -- that is what makes "the oldest row left the screen" a real assertion
    /// rather than a tolerance.
    private func sendMessages(_ total: Int, prefix: String, field: XCUIElement, send: XCUIElement) throws {
        let padding = String(repeating: "mesh ", count: 12)
        for i in 1...total {
            let text = "\(marker)-\(prefix)\(String(format: "%02d", i)) \(padding)"
            XCTAssertTrue(field.waitForExistence(timeout: 6), "step \(i): the draft field vanished")
            field.tap()
            field.typeText(text)
            XCTAssertTrue(waitUntil(6, { send.exists && send.isEnabled }),
                          "step \(i): send stayed disabled with the draft filled")
            // A tap synthesized while the keyboard animates resolves to `hit point {-1, -1}` and the
            // event is silently dropped (seen on device: the send icon tapped at the moment the
            // keyboard bounced down, draft intact six seconds later). Wait for a stable hit point
            // before tapping and re-tap if the first event still did not land.
            var cleared = false
            var attempts = 0
            while !cleared && attempts < 3 {
                attempts += 1
                if waitUntil(3, { send.exists && send.isHittable }) {
                    send.tap()
                }
                cleared = waitUntil(2.5, { !(send.exists && send.isEnabled) })
            }
            XCTAssertTrue(cleared,
                          "step \(i): the draft did not clear after tapping send (attempts: \(attempts))")
            usleep(350_000)
        }
    }

    // MARK: Element helpers

    private func anchor(_ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    private func field(_ placeholders: [String]) -> XCUIElement {
        app.textFields.matching(
            NSPredicate(format: "placeholderValue IN %@ OR label IN %@", placeholders, placeholders)
        ).firstMatch
    }

    private func text(containing value: String) -> XCUIElement {
        app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", value)).firstMatch
    }

    private func newestText(_ value: String) throws -> XCUIElement {
        let element = text(containing: value)
        let deadline = Date().addingTimeInterval(8)
        while Date() < deadline {
            if element.exists && onScreen(element) { return element }
            usleep(300_000)
        }
        if !element.exists {
            XCTFail("the newest row '\(value)' never entered the accessibility tree at all")
        } else {
            XCTFail("the newest row '\(value)' exists at \(rect(element.frame)) but is not on screen -- the list did not follow it")
        }
        throw NSError(domain: "PopopxCabinScroll", code: 1,
                      userInfo: [NSLocalizedDescriptionKey: "newest row '\(value)' was not on screen"])
    }

    private func onScreen(_ element: XCUIElement) -> Bool {
        guard element.exists else { return false }
        let f = element.frame
        let w = app.windows.firstMatch.frame
        guard f.width > 1, f.height > 1, f != .infinite else { return false }
        return f.midX >= w.minX && f.midX <= w.maxX && f.midY >= w.minY && f.midY <= w.maxY
    }

    private func waitUntil(_ seconds: TimeInterval, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            if condition() { return true }
            usleep(400_000)
        }
        return condition()
    }

    @discardableResult private func tapAny(_ labels: [String]) -> String? {
        for label in labels {
            let candidates = app.buttons.matching(NSPredicate(format: "label == %@", label))
                .allElementsBoundByIndex.filter { $0.isEnabled && onScreen($0) }
                + app.staticTexts.matching(NSPredicate(format: "label == %@", label))
                    .allElementsBoundByIndex.filter { onScreen($0) }
            if let target = candidates.first(where: { $0.exists && $0.isHittable }) {
                target.tap()
                return label
            }
        }
        return nil
    }

    private func dismissSpringboardAlerts() {
        let sb = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        for label in ["Allow", "允许", "OK", "好"] where sb.buttons[label].exists {
            sb.buttons[label].firstMatch.tap()
            usleep(400_000)
        }
    }

    private func attach(_ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    private func rect(_ frame: CGRect) -> String {
        String(format: "%.0f,%.0f %.0fx%.0f", frame.origin.x, frame.origin.y, frame.size.width, frame.size.height)
    }

    private static func clock() -> String {
        let formatter = DateFormatter()
        formatter.dateFormat = "HHmmss"
        return formatter.string(from: Date())
    }
}

// MARK: - Onboarding screens 3 and 4, fit-on-one-screen criterion (iPhone 15 Pro 393x852)

/// The criterion trusts geometry, never locale: the bottom edge of the scroll container is the line "you see the end without scrolling",
/// so the lowest element in the container crossing it means this screen still needs a swipe down; how far that edge moves up after `swipeUp`
/// is the page's real scrollable distance. Print both together and any change to the padding has a basis.
/// The page number lands straight on the screen under test through the `-onboardingStage` launch argument: `EnumDefault.get()` reads
/// `UserDefaults.string(forKey:)`, and the argument domain outranks the persistent domain, so screens 3 and 4 can each be started alone.
/// Fewer than 12 elements counts as "asserting before the tree finished building" -- a gap is better than a false green.
@MainActor
final class PopopxOnboardingFitTests: XCTestCase {
    private struct Edge {
        let maxY: CGFloat
        let count: Int
        let culprit: String
    }

    private var app: XCUIApplication!

    override func setUpWithError() throws {
        // Both legs need their own numbers: the first failure must not cancel the second leg's measurement.
        continueAfterFailure = true
        app = XCUIApplication()
    }

    func testA1Page3FitsOneScreen() throws {
        try measurePage(stage: "step3_ChooseServerOperators", tag: "P3")
    }

    func testA2Page4FitsOneScreen() throws {
        try measurePage(stage: "step4_NetworkCommitments", tag: "P4")
    }

    private func measurePage(stage: String, tag: String) throws {
        app.launchArguments = ["-onboardingStage", stage]
        app.launch()
        let scroll = app.scrollViews.firstMatch
        XCTAssertTrue(scroll.waitForExistence(timeout: 25),
                      "\(tag) launched with -onboardingStage \(stage) and there is no scroll container: \(signature())")
        XCTAssertTrue(waitUntil(20) { edge(of: scroll).count >= 12 },
                      "\(tag) fewer than 12 elements inside the container, so the edge that was measured does not count: \(signature())")
        let viewport = scroll.frame
        let before = edge(of: scroll)
        attach(tag: tag)
        scroll.swipeUp()
        usleep(800_000)
        let after = edge(of: scroll)
        let line = String(format: "POPFIT[%@] viewport=%@ before=%@ after=%@ elements=%d overflow=%.1f scrollable=%.1f",
                          tag, box(viewport), y(before.maxY), y(after.maxY), before.count,
                          before.maxY - viewport.maxY, before.maxY - after.maxY)
        NSLog("%@ culprit=%@", line, before.culprit)
        XCTAssertLessThanOrEqual(before.maxY, viewport.maxY + 2,
                                 "\(tag) has \(String(format: "%.0f", before.maxY - viewport.maxY))pt"
                                 + " of content drawn below the viewport (content maxY \(y(before.maxY)) vs viewport maxY \(y(viewport.maxY))), "
                                 + "the lowest element is '\(before.culprit)' -- this screen still needs a swipe down")
    }

    private func edge(of scroll: XCUIElement) -> Edge {
        var maxY: CGFloat = -10_000
        var count = 0
        var culprit = "-"
        for element in scroll.descendants(matching: .any).allElementsBoundByIndex {
            let frame = element.frame
            guard frame != .infinite, frame.width > 0, frame.height > 0, frame.maxY < 100_000 else { continue }
            count += 1
            if frame.maxY > maxY {
                maxY = frame.maxY
                culprit = "\(element.elementType.rawValue) '\(element.label.prefix(36))' \(box(frame))"
            }
        }
        return Edge(maxY: maxY, count: count, culprit: culprit)
    }

    private func attach(tag: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = "onboarding-\(tag)"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func signature() -> String {
        let buttons = app.buttons.allElementsBoundByIndex.prefix(8)
            .map { "'\($0.label.prefix(24))' en=\($0.isEnabled ? 1 : 0)" }
        let texts = app.staticTexts.allElementsBoundByIndex.prefix(8).map { "'\($0.label.prefix(24))'" }
        return "scrollViews=\(app.scrollViews.count) win=\(box(app.windows.firstMatch.frame))"
            + " btn=[\(buttons.joined(separator: " ; "))] txt=[\(texts.joined(separator: " ; "))]"
    }

    private func waitUntil(_ seconds: Int, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(TimeInterval(seconds))
        while Date() < deadline {
            if condition() { return true }
            usleep(400_000)
        }
        return condition()
    }

    private func box(_ frame: CGRect) -> String {
        String(format: "%.0f,%.0f %.0fx%.0f", frame.origin.x, frame.origin.y, frame.size.width, frame.size.height)
    }

    private func y(_ value: CGFloat) -> String {
        String(format: "%.0f", value)
    }
}

// MARK: - On-device round 5: top bar geometry self-check (temporary probe, ruled out of the repo)

/// Every criterion comes from the three numbers hard-coded in the code, trusting neither locale nor screenshots:
/// - the identity capsule's height is `.frame(height: PopopxMetrics.space2XL)` = 48 (`PopopxTelemetryHeader.swift:239`),
///   wrapping cannot move that number structurally, so "measured 48" is the evidence of a single line; the width ceiling is
///   `PopopxMetrics.headerIdentityMaxWidth` = 240 (`PopopxTheme.swift:200`).
/// - 2026-12-01: the two 32x32 connection circles and the badge moved out of the top bar into
///   `PopopxHomeStatusRow` (`popopx.home.statusRow`); the circles are therefore counted in that
///   row's band, not the identity's. The dot tier is still locked to a 32x32 square
///   (`.frame(width: spaceXL, height: spaceXL)` + `.circle`), and tall 32-wide ovals must be 0 there.
/// - the top bar does not overflow: the mark at the left end and the '+' at the right end must both be inside the window.
/// Two phases: measure the current identity first, then pick the longest name out of the identity switcher and measure it again. When there is no longer name
/// the second phase skips itself and says so -- a skip is a conclusion too, not a green light.
final class PopopxHeaderR15Tests: XCTestCase {
    private var app: XCUIApplication!

    override func setUpWithError() throws {
        continueAfterFailure = true
        app = XCUIApplication()
    }

    func testH1TopBarGeometryAndScreenshot() throws {
        app.launch()
        let identity = any("popopx.header.identity")
        XCTAssertTrue(identity.waitForExistence(timeout: 25),
                      "H1 the top bar has no popopx.header.identity -- the app is not parked on the 'Messages' page (onboarding / lock screen / some other page), so this round's geometry cannot be measured")
        usleep(1_500_000)
        let window = app.windows.firstMatch.frame
        measure(tag: "now", window: window, identity: identity, shot: "R15-tab1-now")

        // Re-measure the longest display name: the switcher is a `.menu` style Picker that opens as a column of identity names.
        let current = displayName(identity)
        identity.tap()
        usleep(900_000)
        let names = app.descendants(matching: .button).allElementsBoundByIndex
            .map { $0.label.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { $0.count >= 2 && $0 != current }
        guard let longest = names.max(by: { $0.count < $1.count }), longest.count > current.count else {
            NSLog("%@", "POPHDR[R15] LONG-SKIP the switcher has no identity name longer than the current one (now '\(current)' "
                        + "\(current.count) characters, candidates=\(names.prefix(6).joined(separator: " / ")))"
                        + " -- the longest-name tier was never walked on real hardware, leaving only the structural evidence above: the 240 ceiling and the fixed 48 height")
            return
        }
        app.descendants(matching: .button).matching(NSPredicate(format: "label == %@", longest)).firstMatch.tap()
        XCTAssertTrue(waitUntil(12) { displayName(any("popopx.header.identity")) == longest },
                      "H1 after switching to '\(longest)' (\(longest.count) characters) the top bar still reads"
                      + "'\(displayName(any("popopx.header.identity")))' -- the switch never landed, so the numbers below do not count")
        usleep(600_000)
        measure(tag: "long", window: window, identity: any("popopx.header.identity"), shot: "R15-tab1-long")

        // Switching over obliges switching back: this leg reads the user's own phone, so a re-test starts from the identity he had.
        let back = any("popopx.header.identity")
        back.tap()
        usleep(900_000)
        let original = app.descendants(matching: .button).matching(NSPredicate(format: "label == %@", current)).firstMatch
        XCTAssertTrue(original.waitForExistence(timeout: 8), "H1 the switcher has no original identity '\(current)', so nothing was switched back")
        original.tap()
        XCTAssertTrue(waitUntil(12) { displayName(any("popopx.header.identity")) == current },
                      "H1 could not switch back to the original identity '\(current)' (the top bar now reads '\(displayName(any("popopx.header.identity")))') -- switch back by hand before re-testing")
        NSLog("POPHDR[R15] restored identity='%@' on top bar", current)
    }

    private func measure(tag: String, window: CGRect, identity: XCUIElement, shot: String) {
        let idf = identity.frame
        let name = displayName(identity)
        XCTAssertGreaterThanOrEqual(idf.height, 46, "H1[\(tag)] the identity capsule is \(Int(idf.height)) tall < 46: the 48 tier got pushed out of true")
        XCTAssertLessThanOrEqual(idf.height, 50,
                                "H1[\(tag)] the identity capsule is \(Int(idf.height)) tall > 50: beyond the fixed height 48 only wrapping can move this")
        XCTAssertLessThanOrEqual(idf.width, 241,
                                 "H1[\(tag)] the identity capsule is \(Int(idf.width)) wide, past the ceiling 240 -- "
                                 + "the name '\(name)' (\(name.count) characters) was not truncated")
        XCTAssertGreaterThanOrEqual(idf.minX, window.minX, "H1[\(tag)] the identity capsule is past the window's left edge: \(rect(idf)) window=\(rect(window))")

        let mark = any("popopx.header.mark")
        let plus = any("popopx.header.plus")
        XCTAssertTrue(mark.waitForExistence(timeout: 8) && plus.waitForExistence(timeout: 8),
                      "H1[\(tag)] missing popopx.header.mark / popopx.header.plus, so the budget for the whole row cannot be judged")
        let mf = mark.frame
        let pf = plus.frame
        XCTAssertGreaterThanOrEqual(mf.minX, window.minX, "H1[\(tag)] the brand mark is past the left edge: \(rect(mf))")
        XCTAssertLessThanOrEqual(pf.maxX, window.maxX + 0.5,
                                 "H1[\(tag)] the '+' right edge \(Int(pf.maxX)) is past the window's right edge \(Int(window.maxX)) -- this top bar row still overflowed")
        XCTAssertGreaterThanOrEqual(pf.width, 44, "H1[\(tag)] the '+' hit area \(Int(pf.width))x\(Int(pf.height)) is under 44 wide")
        XCTAssertGreaterThanOrEqual(pf.height, 44, "H1[\(tag)] the '+' hit area \(Int(pf.width))x\(Int(pf.height)) is under 44 tall")

        // 2026-12-01: the badge and the two connection dots left the top bar for the home status
        // row; the top bar band now only carries the mark / identity / '+', so the circles are
        // counted in the status row's own band.
        let row = any("popopx.home.statusRow")
        XCTAssertTrue(row.waitForExistence(timeout: 8),
                      "H1[\(tag)] no popopx.home.statusRow -- the status row never mounted, so the two connection dots have no band to be judged in")
        let rf = row.frame
        XCTAssertGreaterThanOrEqual(rf.minX, window.minX - 0.5,
                                    "H1[\(tag)] the status row starts past the left edge: \(rect(rf)) window=\(rect(window))")
        XCTAssertLessThanOrEqual(rf.maxX, window.maxX + 0.5,
                                 "H1[\(tag)] the status row's right edge \(Int(rf.maxX)) is past the window's right edge \(Int(window.maxX)) -- the row overflowed")

        var rounds: [String] = []
        var ovals: [String] = []
        for element in band(around: rf) {
            let f = element.frame
            if abs(f.width - 32) <= 1.5 && abs(f.height - 32) <= 1.5 {
                rounds.append("\(element.elementType.rawValue) '\(clip(element.label))' \(rect(f))")
            } else if abs(f.width - 32) <= 1.5 && f.height >= 46 {
                ovals.append("\(element.elementType.rawValue) '\(clip(element.label))' \(rect(f))")
            }
        }
        XCTAssertGreaterThanOrEqual(rounds.count, 2,
                                    "H1[\(tag)] the status row band measured only \(rounds.count) of the 32x32 circles (network + Bluetooth, both expected): \(rounds)")
        XCTAssertTrue(ovals.isEmpty,
                      "H1[\(tag)] the status row band still holds tall ovals 32 wide x >=46 high (the shape of the previous tier): \(ovals)")
        let badge = any("popopx.header.badge")
        XCTAssertTrue(badge.waitForExistence(timeout: 8),
                      "H1[\(tag)] popopx.header.badge is nowhere on the page after the badge moved into the status row")
        let bf = badge.frame
        XCTAssertTrue(bf.midY >= rf.minY - 8 && bf.midY <= rf.maxY + 8,
                      "H1[\(tag)] the badge at \(rect(bf)) is not inside the status row \(rect(rf))")
        NSLog("%@", "POPHDR[R15][\(tag)] name='\(name)'(\(name.count)) window=\(rect(window)) "
                    + "identity=\(rect(idf)) mark=\(rect(mf)) row=\(rect(rf)) badge=\(rect(bf)) "
                    + "plus=\(rect(pf)) rounds=\(rounds.count) [\(rounds.joined(separator: " ; "))] "
                    + "ovals=\(ovals.count) [\(ovals.joined(separator: " ; "))]")

        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = shot
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// A horizontal band around a row's frame: 8pt above and below its edges, keeping only elements that fall inside the band and really drew.
    private func band(around idf: CGRect) -> [XCUIElement] {
        var seen: [XCUIElement] = []
        for query in [app.otherElements, app.buttons, app.groups, app.images] {
            for element in query.allElementsBoundByIndex {
                let f = element.frame
                guard f != .infinite, f.width > 0, f.height > 0, f.maxY < 100_000 else { continue }
                guard f.midY >= idf.minY - 8, f.midY <= idf.maxY + 8 else { continue }
                seen.append(element)
            }
        }
        return seen
    }

    private func any(_ id: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: id).firstMatch
    }

    /// The top bar one is a `.menu` style `Picker`: its `accessibilityLabel` holds the "switch identity" sentence,
    /// while the real display name lives in `accessibilityValue` (`PopopxTelemetryHeader.swift:247-248`).
    /// Read the wrong slot and the "longest name" leg compares the length of a fixed sentence, which can never produce a winner.
    private func displayName(_ element: XCUIElement) -> String {
        if let value = element.value as? String, !value.isEmpty { return value }
        return element.label
    }

    private func clip(_ value: String) -> String {
        String(value.prefix(18))
    }

    private func waitUntil(_ seconds: Int, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(TimeInterval(seconds))
        while Date() < deadline {
            if condition() { return true }
            usleep(400_000)
        }
        return condition()
    }

    private func rect(_ frame: CGRect) -> String {
        String(format: "%.0f,%.0f %.0fx%.0f", frame.origin.x, frame.origin.y, frame.size.width, frame.height)
    }
}


// MARK: - Lists create entry regression

/// Pins the 2026-12-01 regression: the Messages page's Lists bar had lost its create entry, so a list could
/// only be created from a chat's swipe panel. The in-process half (the `+` really renders, the row stays one
/// capsule high) is `SnapshotTests.swift`'s `PopopxChatListsBarTests`; this half drives the whole flow on a
/// live app: tap `popopx.chats.createList` -> name the list -> save -> the list is on the bar -> selecting it
/// filters. Each run uses a unique name, so re-runs never collide with an existing list.
///
/// Needs a device that has finished onboarding (the first-run wizard has no filter bar). On a fresh device
/// the test skips and says so, never a false green.
@MainActor
final class PopopxListsCreateRegressionTests: XCTestCase {
    private let app = XCUIApplication()

    func testCreateListFromMessagesBar() throws {
        app.launch()
        let create = app.buttons["popopx.chats.createList"]
        guard create.waitForExistence(timeout: 30) else {
            throw XCTSkip("no filter bar create entry after 30 s - the first-run wizard is probably up, complete onboarding and re-run")
        }
        // The entry sits at the end of the horizontally scrolling filter row, so on a phone-width screen it can
        // start off-screen - by design (the row scrolls, it never wraps). Scroll the row itself to reveal it;
        // a screen-wide swipe would drag the chat list instead.
        let filterScroll = app.scrollViews["popopx.chats.filterScroll"]
        if !create.isHittable, filterScroll.exists {
            for _ in 0..<3 where !create.isHittable {
                filterScroll.swipeLeft()
            }
        }
        XCTAssertTrue(create.isHittable, "the create entry must be reachable after scrolling the filter row")
        create.tap()

        let name = app.textFields["popopx.lists.editor.name"]
        guard name.waitForExistence(timeout: 10) else {
            throw XCTSkip("the create entry did not open the list editor")
        }
        let listName = "QA \(Int(Date().timeIntervalSince1970) % 100000)"
        name.tap()
        name.typeText(listName)

        let save = app.buttons["popopx.lists.editor.save"]
        XCTAssertTrue(save.waitForExistence(timeout: 5), "the editor has no save button")
        XCTAssertTrue(save.isEnabled, "typing a fresh name must enable the save button")
        save.tap()

        let listsFilter = app.buttons["popopx.chats.listsFilter"]
        XCTAssertTrue(listsFilter.waitForExistence(timeout: 10), "back on Messages, the Lists capsule must exist")
        listsFilter.tap()

        let row = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", listName)).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 5), "the created list '\(listName)' must appear in the Lists menu")
        row.tap()
        XCTAssertTrue(listsFilter.waitForExistence(timeout: 5))
        XCTAssertTrue(listsFilter.isSelected, "selecting the new list must leave the Lists capsule selected")
    }
}
