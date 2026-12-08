//
//  PopopxAutoReplyTests.swift
//  POPOPX Snapshot
//
//  Pins the auto-reply contract the 2026-12-08 ruling set: a pure decision table (draft by
//  default, whitelist auto-send, risky / quiet / looping messages downgraded to drafts), the
//  wire marker that stops two assistants from answering each other, and the coordinator whose
//  only inputs are injected seams — no model, network or real clock is involved.
//

import XCTest
@testable import POPOPX

// MARK: - Fixtures

/// 2027-01-15T08:00:00Z. Only used where "now" is compared arithmetically; every quiet-hours test
/// builds a local wall-clock date instead, because the policy reads the user's calendar.
private let autoReplyEpoch = Date(timeIntervalSince1970: 1_800_000_000)

private func autoReplySettings(
    mode: PopopxAutoReplySettings.Mode = .draft,
    whitelist: [Int64] = [],
    override: PopopxAutoReplySettings.ChatOverride? = nil,
    contactId: Int64 = 7,
    quiet: Bool = false
) -> PopopxAutoReplySettings {
    var settings = PopopxAutoReplySettings()
    settings.mode = mode
    settings.whitelist = whitelist
    settings.quietEnabled = quiet
    if let override { settings.setOverride(override, for: contactId) }
    return settings
}

private func autoReplyEvaluate(
    settings: PopopxAutoReplySettings,
    contactId: Int64 = 7,
    text: String = "你好，明天见",
    now: Date = autoReplyEpoch,
    minuteOfDay: Int = 12 * 60,
    recent: [Date] = [],
    membership: Bool = true
) -> PopopxAutoReplyDecision {
    PopopxAutoReplyPolicy.decide(.init(
        settings: settings,
        contactId: contactId,
        text: text,
        now: now,
        minuteOfDay: minuteOfDay,
        recentAutoSends: recent,
        membershipAllowed: membership
    ))
}

// MARK: - Policy

final class PopopxAutoReplyPolicyTests: XCTestCase {
    func testGlobalDraftModeStagesADraft() {
        XCTAssertEqual(autoReplyEvaluate(settings: autoReplySettings()), .draft(.globalDefault))
    }

    func testMembershipDeniedIsSilent() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), membership: false),
            .silent
        )
    }

    func testGlobalOffIsSilent() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(mode: .off, whitelist: [7])),
            .silent
        )
    }

    func testEmptyAndMarkerCarryingMessagesAreSilent() {
        XCTAssertEqual(autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), text: "   "), .silent)
        XCTAssertEqual(
            autoReplyEvaluate(
                settings: autoReplySettings(whitelist: [7]),
                text: "收到\n\n\(PopopxAutoReplyComposer.markerTag)"
            ),
            .silent
        )
    }

    func testWhitelistedContactSendsAutomatically() {
        XCTAssertEqual(autoReplyEvaluate(settings: autoReplySettings(whitelist: [7])), .autoSend)
        // The whitelist is per contact: someone else stays on the draft tier.
        XCTAssertEqual(autoReplyEvaluate(settings: autoReplySettings(whitelist: [8])), .draft(.globalDefault))
    }

    func testPerChatOffSilencesAWhitelistedContact() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7], override: .off)),
            .silent
        )
    }

    func testPerChatDraftForcesTheDraftTier() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7], override: .draft)),
            .draft(.forcedPerChat)
        )
    }

    // MARK: High-risk downgrade

    func testMoneyMentionDegradesToDraft() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), text: "能给我转账 200 吗"),
            .draft(.risky(.money))
        )
    }

    func testCredentialMentionDegradesToDraft() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), text: "把收到的验证码发我"),
            .draft(.risky(.credentials))
        )
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), text: "what is the login code?"),
            .draft(.risky(.credentials))
        )
    }

    func testPrivateScheduleMentionDegradesToDraft() {
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), text: "明天下午有空吗"),
            .draft(.risky(.privateSchedule))
        )
    }

    func testRiskTermsRespectWordBoundaries() {
        // The same term inside a longer word must not fire the downgrade.
        XCTAssertNil(PopopxAutoReplyRisk.classify("cryptography notes for the team"))
        XCTAssertNil(PopopxAutoReplyRisk.classify("the prototype ships on time"))
        // Controls: the exact terms do fire, punctuation and casing included.
        XCTAssertEqual(PopopxAutoReplyRisk.classify("send the OTP now")?.category, .credentials)
        XCTAssertEqual(PopopxAutoReplyRisk.classify("OTP: 123456")?.category, .credentials)
        XCTAssertEqual(PopopxAutoReplyRisk.classify("please wire transfer today")?.category, .money)
    }

    // MARK: Quiet hours

    func testQuietHoursDowngradeToDraftAcrossMidnight() {
        let settings = autoReplySettings(whitelist: [7], quiet: true) // 22:00 → 08:00
        XCTAssertEqual(autoReplyEvaluate(settings: settings, minuteOfDay: 23 * 60), .draft(.quietHours))
        XCTAssertEqual(autoReplyEvaluate(settings: settings, minuteOfDay: 7 * 60 + 30), .draft(.quietHours))
        XCTAssertEqual(autoReplyEvaluate(settings: settings, minuteOfDay: 8 * 60), .autoSend)
        XCTAssertEqual(autoReplyEvaluate(settings: settings, minuteOfDay: 21 * 60 + 59), .autoSend)
    }

    func testQuietWindowBoundaries() {
        XCTAssertTrue(PopopxAutoReplyPolicy.isQuiet(22 * 60, start: 22 * 60, end: 8 * 60))
        XCTAssertTrue(PopopxAutoReplyPolicy.isQuiet(0, start: 22 * 60, end: 8 * 60))
        XCTAssertFalse(PopopxAutoReplyPolicy.isQuiet(8 * 60, start: 22 * 60, end: 8 * 60))
        // An equal pair is "no window", never a full-day mute.
        XCTAssertFalse(PopopxAutoReplyPolicy.isQuiet(12 * 60, start: 9 * 60, end: 9 * 60))
        // A non-wrapping window is inclusive at the start, exclusive at the end.
        XCTAssertTrue(PopopxAutoReplyPolicy.isQuiet(9 * 60, start: 9 * 60, end: 17 * 60))
        XCTAssertFalse(PopopxAutoReplyPolicy.isQuiet(17 * 60, start: 9 * 60, end: 17 * 60))
    }

    // MARK: Loop breaker

    func testLoopBreakerTripsAfterThreeSendsInTheWindow() {
        let now = autoReplyEpoch
        let recent = [60.0, 600.0, 1500.0].map { now.addingTimeInterval(-$0) }
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), now: now, recent: recent),
            .draft(.loopBreaker)
        )
        // Two in the window is still under the breaker.
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), now: now, recent: Array(recent.prefix(2))),
            .autoSend
        )
        // Stale sends fall out of the 30-minute window: the peer gets answered again.
        let stale = [31 * 60.0, 40 * 60.0, 50 * 60.0].map { now.addingTimeInterval(-$0) }
        XCTAssertEqual(
            autoReplyEvaluate(settings: autoReplySettings(whitelist: [7]), now: now, recent: stale),
            .autoSend
        )
    }

    func testRiskOutranksQuietAndLoopBreaker() {
        let now = autoReplyEpoch
        let recent = [60.0, 120.0, 180.0].map { now.addingTimeInterval(-$0) }
        XCTAssertEqual(
            autoReplyEvaluate(
                settings: autoReplySettings(whitelist: [7], quiet: true),
                text: "帮我付款",
                now: now,
                minuteOfDay: 23 * 60,
                recent: recent
            ),
            .draft(.risky(.money))
        )
    }
}

// MARK: - Loop ledger persistence

final class PopopxAutoReplyLoopLedgerTests: XCTestCase {
    func testLedgerPersistsAndPrunes() throws {
        let suite = "popopx.autoreply.ledger.tests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let now = autoReplyEpoch

        PopopxAutoReplyLoopLedger.noteSend(contactId: 7, at: now.addingTimeInterval(-120), defaults: defaults)
        PopopxAutoReplyLoopLedger.noteSend(contactId: 7, at: now.addingTimeInterval(-60), defaults: defaults)
        XCTAssertEqual(PopopxAutoReplyLoopLedger.recentSends(contactId: 7, now: now, defaults: defaults).count, 2)
        // The ledger is per conversation.
        XCTAssertTrue(PopopxAutoReplyLoopLedger.recentSends(contactId: 8, now: now, defaults: defaults).isEmpty)

        // Re-read later through the same store: a relaunch cannot hand a looping peer a fresh
        // allowance, because the rows live on disk, not in memory.
        let reread = PopopxAutoReplyLoopLedger.recentSends(
            contactId: 7,
            now: now.addingTimeInterval(601),
            defaults: defaults
        )
        XCTAssertEqual(reread.count, 2)

        // Past the window every row is pruned away.
        XCTAssertTrue(
            PopopxAutoReplyLoopLedger.recentSends(contactId: 7, now: now.addingTimeInterval(31 * 60), defaults: defaults).isEmpty
        )
    }
}

// MARK: - Composer

final class PopopxAutoReplyComposerTests: XCTestCase {
    func testMarkerAppendsOnlyWhenEnabled() {
        var settings = PopopxAutoReplySettings()
        XCTAssertEqual(PopopxAutoReplyComposer.outgoing("好的", settings: settings), "好的\n\n[本机助理·自动应答]")
        settings.markerEnabled = false
        XCTAssertEqual(PopopxAutoReplyComposer.outgoing("好的", settings: settings), "好的")
    }

    func testCarriesMarkerDetectsTheWireLiteral() {
        XCTAssertTrue(PopopxAutoReplyComposer.carriesMarker("好的\n\n[本机助理·自动应答]"))
        XCTAssertFalse(PopopxAutoReplyComposer.carriesMarker("好的"))
    }

    func testPromptCarriesRoleNormsCustomInstructionsAndTheIncomingLine() {
        var settings = PopopxAutoReplySettings()
        settings.role = .friend
        settings.customPrompt = "称呼对方为 王工"
        settings.norms = ["保持简短"]
        let prompt = PopopxAutoReplyComposer.prompt(incoming: "明天见", history: ["在吗", "在的"], settings: settings)
        XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.roleLine(.friend)))
        XCTAssertTrue(prompt.contains("Extra instructions from the owner: 称呼对方为 王工"))
        XCTAssertTrue(prompt.contains("- 保持简短"))
        XCTAssertTrue(prompt.contains("Never promise payments"))
        XCTAssertTrue(prompt.contains("在的"))
        XCTAssertTrue(prompt.contains("New message: 明天见"))
        XCTAssertTrue(prompt.contains("Simplified Chinese"))
        XCTAssertFalse(prompt.contains("Reply in English"))
    }

    func testPromptAsksForEnglishForLatinInput() {
        let prompt = PopopxAutoReplyComposer.prompt(
            incoming: "see you tomorrow",
            history: [],
            settings: PopopxAutoReplySettings()
        )
        XCTAssertTrue(prompt.contains("Reply in English"))
        XCTAssertTrue(prompt.contains("(none)"))
    }

    func testPromptKeepsOnlyFiveHistoryLines() {
        let history = (1...8).map { "line\($0)" }
        let prompt = PopopxAutoReplyComposer.prompt(incoming: "hi", history: history, settings: PopopxAutoReplySettings())
        XCTAssertFalse(prompt.contains("line1\n"))
        XCTAssertFalse(prompt.contains("line3\n"))
        XCTAssertTrue(prompt.contains("line4"))
        XCTAssertTrue(prompt.contains("line8"))
    }
}

// MARK: - Settings

final class PopopxAutoReplySettingsTests: XCTestCase {
    func testDefaultsAreTheSafeTier() {
        let settings = PopopxAutoReplySettings()
        XCTAssertEqual(settings.mode, .draft)
        XCTAssertTrue(settings.whitelist.isEmpty)
        XCTAssertTrue(settings.overrides.isEmpty)
        XCTAssertTrue(settings.markerEnabled)
        XCTAssertTrue(settings.quietEnabled)
        XCTAssertEqual(settings.quietStartMinute, 22 * 60)
        XCTAssertEqual(settings.quietEndMinute, 8 * 60)
        XCTAssertEqual(settings.norms.count, 5)
    }

    func testSettingsRoundTripThroughJSON() throws {
        var settings = PopopxAutoReplySettings()
        settings.mode = .off
        settings.whitelist = [7, 9]
        settings.setOverride(.draft, for: 7)
        settings.role = .support
        settings.customPrompt = "签名: 小助"
        settings.norms = ["一"]
        settings.quietEnabled = false
        settings.quietStartMinute = 60
        settings.quietEndMinute = 120
        settings.markerEnabled = false

        let data = try JSONEncoder().encode(settings)
        XCTAssertEqual(try JSONDecoder().decode(PopopxAutoReplySettings.self, from: data), settings)
    }

    func testMissingFieldsFallBackInsteadOfFailing() throws {
        // A blob written before quiet hours existed still loads, with the new fields defaulted.
        let legacy = Data(#"{"mode":"off"}"#.utf8)
        let decoded = try JSONDecoder().decode(PopopxAutoReplySettings.self, from: legacy)
        XCTAssertEqual(decoded.mode, .off)
        XCTAssertTrue(decoded.quietEnabled)
        XCTAssertEqual(decoded.quietStartMinute, 22 * 60)
        XCTAssertEqual(decoded.norms.count, 5)
    }

    func testWhitelistAndOverrideHelpers() {
        var settings = PopopxAutoReplySettings()
        settings.setWhitelisted(true, contactId: 7)
        settings.setWhitelisted(true, contactId: 7)
        XCTAssertEqual(settings.whitelist, [7])
        settings.setWhitelisted(false, contactId: 7)
        XCTAssertTrue(settings.whitelist.isEmpty)

        settings.setOverride(.off, for: 7)
        XCTAssertEqual(settings.override(for: 7), .off)
        settings.setOverride(nil, for: 7)
        XCTAssertNil(settings.override(for: 7))
    }

    @MainActor
    func testStorePersistsEachWrite() throws {
        let suite = "popopx.autoreply.store.tests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let store = PopopxAutoReplyStore(defaults: defaults)
        var settings = store.settings
        settings.mode = .off
        settings.whitelist = [7]
        store.settings = settings

        XCTAssertEqual(PopopxAutoReplyStore.load(from: defaults), settings)
        // A fresh store over the same defaults reads it back.
        XCTAssertEqual(PopopxAutoReplyStore(defaults: defaults).settings, settings)
    }
}

// MARK: - Coordinator

/// Stub seams for the coordinator: generation returns a canned sentence, the sender records
/// calls, staging appends. Nothing here touches the model, the network or the chat store.
@MainActor
private final class AutoReplyHarness {
    let suite: String
    let defaults: UserDefaults
    let store: PopopxAutoReplyStore
    var staged: [PopopxAutoReplySuggestion] = []
    var sent: [(text: String, contactId: Int64)] = []
    var generated: String? = "好的，收到。"
    var senderOutcome: PopopxAssistantMessageSender.Outcome = .sent
    var membership = true
    var facts: PopopxAutoReplyChatFacts? = PopopxAutoReplyChatFacts(recipientName: "张三", history: ["上一条消息"])
    var now = Date(timeIntervalSince1970: 1_800_000_000)

    lazy var coordinator = PopopxAutoReplyCoordinator(
        store: store,
        defaults: defaults,
        now: { [weak self] in self?.now ?? Date() },
        facts: { [weak self] _ in self?.facts },
        membership: { [weak self] in self?.membership ?? false },
        generator: { [weak self] _, _, _ in self?.generated },
        sender: { [weak self] text, contactId in
            guard let self else { return .failed }
            self.sent.append((text, contactId))
            return self.senderOutcome
        },
        stage: { [weak self] suggestion in self?.staged.append(suggestion) }
    )

    init(_ settings: PopopxAutoReplySettings) {
        suite = "popopx.autoreply.coordinator.tests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suite)!
        store = PopopxAutoReplyStore(defaults: defaults)
        store.settings = settings
    }

    func cleanUp() {
        defaults.removePersistentDomain(forName: suite)
    }
}

@MainActor
final class PopopxAutoReplyCoordinatorTests: XCTestCase {
    /// A local wall-clock date, because the policy reads the device calendar for quiet hours.
    private func localDate(hour: Int, minute: Int = 0) -> Date {
        Calendar.current.date(
            from: DateComponents(year: 2026, month: 12, day: 8, hour: hour, minute: minute)
        )!
    }

    func testDraftModeStagesALocalSuggestion() async {
        let harness = AutoReplyHarness(autoReplySettings())
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)

        await harness.coordinator.handle(contactId: 7, text: "你好")

        XCTAssertEqual(harness.staged.count, 1)
        XCTAssertEqual(harness.staged.first?.contactId, 7)
        XCTAssertEqual(harness.staged.first?.recipient, "张三")
        XCTAssertEqual(harness.staged.first?.body, "好的，收到。")
        XCTAssertEqual(harness.staged.first?.trigger, .globalDefault)
        XCTAssertTrue(harness.sent.isEmpty)
    }

    func testWhitelistedContactGetsADirectSendWithTheMarker() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertEqual(harness.sent.count, 1)
        XCTAssertEqual(harness.sent.first?.contactId, 7)
        XCTAssertEqual(harness.sent.first?.text, "好的，收到。\n\n[本机助理·自动应答]")
        XCTAssertTrue(harness.staged.isEmpty)
        // A sent reply lands in the ledger, which is what the breaker reads next time.
        XCTAssertEqual(
            PopopxAutoReplyLoopLedger.recentSends(contactId: 7, now: harness.now, defaults: harness.defaults).count,
            1
        )
    }

    func testMarkerDisabledSendsTheBareBody() async {
        var settings = autoReplySettings(whitelist: [7])
        settings.markerEnabled = false
        let harness = AutoReplyHarness(settings)
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertEqual(harness.sent.first?.text, "好的，收到。")
    }

    func testRiskyMessageDegradesToADraftEvenWhenWhitelisted() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)

        await harness.coordinator.handle(contactId: 7, text: "麻烦转我 500 块")

        XCTAssertTrue(harness.sent.isEmpty)
        XCTAssertEqual(harness.staged.count, 1)
        XCTAssertEqual(harness.staged.first?.trigger, .risky(.money))
    }

    func testQuietHoursStageADraftInsteadOfSending() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7], quiet: true))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 23)

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertTrue(harness.sent.isEmpty)
        XCTAssertEqual(harness.staged.first?.trigger, .quietHours)

        // Control: the same setup at noon sends.
        harness.now = localDate(hour: 12)
        await harness.coordinator.handle(contactId: 7, text: "你好呀")
        XCTAssertEqual(harness.sent.count, 1)
    }

    func testLoopBreakerStagesADraftAndRecoversAfterTheWindow() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)
        for offset in [300.0, 200.0, 100.0] {
            PopopxAutoReplyLoopLedger.noteSend(
                contactId: 7,
                at: harness.now.addingTimeInterval(-offset),
                defaults: harness.defaults
            )
        }

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertTrue(harness.sent.isEmpty)
        XCTAssertEqual(harness.staged.first?.trigger, .loopBreaker)

        // Past the window every row is stale again, so the allowance is back.
        harness.now = localDate(hour: 12, minute: 31)
        await harness.coordinator.handle(contactId: 7, text: "第二条")
        XCTAssertEqual(harness.sent.count, 1)
    }

    func testMarkerEchoIsIgnored() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)

        await harness.coordinator.handle(
            contactId: 7,
            text: "收到\n\n\(PopopxAutoReplyComposer.markerTag)"
        )

        XCTAssertTrue(harness.staged.isEmpty)
        XCTAssertTrue(harness.sent.isEmpty)
    }

    func testGeneratorFailureSendsNothing() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)
        harness.generated = nil

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertTrue(harness.staged.isEmpty)
        XCTAssertTrue(harness.sent.isEmpty)
    }

    func testSendFailureDegradesToADraft() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)
        harness.senderOutcome = .failed

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertEqual(harness.staged.count, 1)
        XCTAssertEqual(harness.staged.first?.trigger, .sendFailed)
        // A failed send must not burn loop-breaker allowance.
        XCTAssertTrue(
            PopopxAutoReplyLoopLedger.recentSends(contactId: 7, now: harness.now, defaults: harness.defaults).isEmpty
        )
    }

    func testQueuedSendCountsForTheLoopBreaker() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)
        harness.senderOutcome = .queued

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertEqual(harness.sent.count, 1)
        XCTAssertTrue(harness.staged.isEmpty)
        XCTAssertEqual(
            PopopxAutoReplyLoopLedger.recentSends(contactId: 7, now: harness.now, defaults: harness.defaults).count,
            1
        )
    }

    func testMembershipDeniedSendsNothing() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)
        harness.membership = false

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertTrue(harness.staged.isEmpty)
        XCTAssertTrue(harness.sent.isEmpty)
    }

    func testUnknownConversationIsSkipped() async {
        let harness = AutoReplyHarness(autoReplySettings(whitelist: [7]))
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)
        harness.facts = nil

        await harness.coordinator.handle(contactId: 7, text: "你好呀")

        XCTAssertTrue(harness.staged.isEmpty)
        XCTAssertTrue(harness.sent.isEmpty)
    }

    func testObserveIncomingSkipsMachineEnvelopes() async {
        let harness = AutoReplyHarness(autoReplySettings())
        defer { harness.cleanUp() }
        harness.now = localDate(hour: 12)

        harness.coordinator.observeIncoming(contactId: 7, text: "::popopx_sys:: ping")
        harness.coordinator.observeIncoming(contactId: 7, text: "PPXBC1|payload")
        harness.coordinator.observeIncoming(contactId: 7, text: "你好")
        // The dispatch goes through an unstructured main-actor task; the positive control below
        // proves the window, so a single staged draft for one of three lines is the assertion.
        try? await Task.sleep(nanoseconds: 200_000_000)

        XCTAssertEqual(harness.staged.count, 1)
        XCTAssertEqual(harness.staged.first?.body, "好的，收到。")
    }
}
