import XCTest
@testable import POPOPX

// MARK: - Mock calendar

/// The scripted `PopopxEcoCalendarAccess`: grants, events and write results are test inputs, and
/// every call is counted so "the helper is off, so nothing was read" is an assertion about zero
/// calls — not about discarded results.
@MainActor
private final class PopopxMockCalendarAccess: PopopxEcoCalendarAccess {
    var granted: Bool
    var events: [PopopxRawCalendarEvent]
    var applyResult = true
    private(set) var rawEventsCalls = 0
    private(set) var requestCalls = 0
    private(set) var applied: [PopopxCalendarWrite] = []

    init(granted: Bool, events: [PopopxRawCalendarEvent] = []) {
        self.granted = granted
        self.events = events
    }

    func rawEvents(windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64) async -> [PopopxRawCalendarEvent] {
        rawEventsCalls += 1
        return events
    }

    func resolveEventId(words: String, windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64) async -> String? { nil }

    func apply(_ write: PopopxCalendarWrite) async -> Bool {
        applied.append(write)
        return applyResult
    }

    func permissionsGranted() -> Bool { granted }

    func requestPermissions() async -> Bool {
        requestCalls += 1
        granted = true
        return true
    }
}

@MainActor
private final class PopopxScheduleCapture {
    var observed: [String?] = []
}

// MARK: - Bridge

/// Pins the calendar assistant's privacy contract: zero reads while the toggle is off or the
/// grant is missing, a prompt line that carries times and nothing else, and writes only through
/// the confirmed draft.
@MainActor
final class PopopxLocalCalendarBridgeTests: XCTestCase {

    private var suite: String!
    private var defaults: UserDefaults!

    override func setUp() async throws {
        suite = "popopx.calendar.bridge.tests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suite)
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suite)
    }

    private func localDate(day: Int = 10, hour: Int, minute: Int = 0) -> Date {
        Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: day, hour: hour, minute: minute))!
    }

    /// The fixture carries a real title, place and note so the leak assertions below have
    /// something to look for.
    private func event(
        day: Int = 10,
        startHour: Int,
        startMinute: Int = 0,
        endHour: Int,
        endMinute: Int = 0
    ) -> PopopxRawCalendarEvent {
        let start = PopopxCalendarCivilTime.epochMinutes(localDate(day: day, hour: startHour, minute: startMinute))
        let end = PopopxCalendarCivilTime.epochMinutes(localDate(day: day, hour: endHour, minute: endMinute))
        return PopopxRawCalendarEvent(
            startEpochMinutes: start,
            endEpochMinutes: end,
            title: "牙医复诊",
            location: "和睦诊所",
            attendees: [],
            notes: "带上医保卡"
        )
    }

    // MARK: Gating

    func testDisabledOrUngrantedBridgePerformsZeroReads() async {
        let mock = PopopxMockCalendarAccess(granted: true, events: [event(startHour: 15, endHour: 16)])
        let bridge = PopopxLocalCalendarBridge(calendar: mock, defaults: defaults)

        // Default is off; the mock would answer happily, so zero calls proves the gate, not the mock.
        XCTAssertFalse(bridge.isEnabled)
        let offWindows = await bridge.todayBusyWindows(now: localDate(hour: 9))
        let offPrompt = await bridge.schedulePromptContext(now: localDate(hour: 9))
        XCTAssertNil(offWindows)
        XCTAssertNil(offPrompt)
        XCTAssertEqual(mock.rawEventsCalls, 0, "off must mean zero EventKit reads")

        // On, but the OS grant is missing → still zero reads.
        bridge.setEnabled(true)
        mock.granted = false
        let ungrantedWindows = await bridge.todayBusyWindows(now: localDate(hour: 9))
        XCTAssertNil(ungrantedWindows)
        XCTAssertEqual(mock.rawEventsCalls, 0, "no grant must mean zero EventKit reads")

        // Control: on + granted → exactly one read, and the window comes back.
        mock.granted = true
        let windows = await bridge.todayBusyWindows(now: localDate(hour: 9))
        XCTAssertEqual(mock.rawEventsCalls, 1)
        XCTAssertEqual(windows?.map(\.rangeText), ["15:00–16:00"])
    }

    func testPromptContextCarriesTimesOnly() async {
        let mock = PopopxMockCalendarAccess(granted: true, events: [event(startHour: 15, endHour: 16)])
        let bridge = PopopxLocalCalendarBridge(calendar: mock, defaults: defaults)
        bridge.setEnabled(true)

        let line = await bridge.schedulePromptContext(now: localDate(hour: 9))
        XCTAssertEqual(
            line,
            "The owner's calendar is already busy 15:00–16:00 today (local time). "
                + "If the contact proposes a time inside a busy block, do not accept it; "
                + "offer a nearby time outside those blocks instead."
        )
        for leak in ["牙医", "诊所", "医保卡"] {
            XCTAssertFalse(line?.contains(leak) == true, "the summary must not leak \(leak)")
        }
    }

    func testEmptyDaySaysSo() async {
        let mock = PopopxMockCalendarAccess(granted: true)
        let bridge = PopopxLocalCalendarBridge(calendar: mock, defaults: defaults)
        bridge.setEnabled(true)
        let line = await bridge.schedulePromptContext(now: localDate(hour: 9))
        XCTAssertEqual(line, "No busy blocks are booked on the owner's calendar for the rest of today.")
    }

    func testWriteIsRefusedWhileDisabled() async {
        let mock = PopopxMockCalendarAccess(granted: true)
        let bridge = PopopxLocalCalendarBridge(calendar: mock, defaults: defaults)
        let start = PopopxCalendarCivilTime.epochMinutes(localDate(day: 11, hour: 15))
        let write = PopopxCalendarWrite.insert(title: "喝茶", startEpochMinutes: start, endEpochMinutes: start + 60)
        let refused = await bridge.apply(write)
        XCTAssertFalse(refused)
        XCTAssertTrue(mock.applied.isEmpty)
    }

    // MARK: Prompt injection

    func testPromptCarriesScheduleContextAndSwapsThePrivacyRule() {
        let settings = PopopxAutoReplySettings()
        let without = PopopxAutoReplyComposer.prompt(incoming: "明天有空吗", history: [], settings: settings)
        XCTAssertTrue(without.contains("- Never mention or reveal the owner's calendar"))
        XCTAssertFalse(without.contains("Private context"))

        let busy = "The owner's calendar is already busy 15:00–16:00 today (local time)."
        let with = PopopxAutoReplyComposer.prompt(
            incoming: "明天有空吗",
            history: [PopopxAutoReplyHistoryLine(text: "你好", fromOwner: false)],
            settings: settings,
            scheduleContext: busy
        )
        XCTAssertTrue(with.contains(busy))
        XCTAssertTrue(with.contains("Private context"))
        XCTAssertFalse(with.contains("Never mention or reveal the owner's calendar"), "the blanket ban would turn the line into dead weight")
        XCTAssertTrue(with.hasSuffix(PopopxAutoReplyComposer.ownerAnchorTag), "the anchor must stay last")
        XCTAssertTrue(with.contains(PopopxAutoReplyComposer.contactTag))
    }

    func testCoordinatorPassesTheBridgeSummaryToTheGenerator() async {
        let store = PopopxAutoReplyStore(defaults: defaults)
        var settings = PopopxAutoReplySettings()
        settings.mode = .draft
        store.settings = settings
        let capture = PopopxScheduleCapture()
        let coordinator = PopopxAutoReplyCoordinator(
            store: store,
            defaults: defaults,
            now: { self.localDate(hour: 12) },
            facts: { _ in PopopxAutoReplyChatFacts(recipientName: "张三", history: []) },
            membership: { true },
            generator: { _, _, _, schedule, _, _ in
                await MainActor.run { capture.observed.append(schedule) }
                return "好的，收到。"
            },
            schedule: { "BUSY 15:00–16:00" },
            sender: { _, _ in .sent },
            stage: { _ in }
        )
        await coordinator.handle(contactId: 7, text: "在吗")
        XCTAssertEqual(capture.observed, ["BUSY 15:00–16:00"])
    }

    // MARK: Rules extraction

    func testRulesExtractorFindsTomorrowAfternoon() async {
        let now = localDate(day: 10, hour: 9)
        let draft = await PopopxCalendarDraftExtractor.extract(
            from: "明天下午3点在茶馆喝茶",
            now: now,
            complete: { _ in nil }
        )
        guard let draft else { return XCTFail("a clock time and a day word must produce a draft") }
        XCTAssertEqual(draft.startEpochMinutes, PopopxCalendarCivilTime.epochMinutes(localDate(day: 11, hour: 15)))
        XCTAssertEqual(draft.endEpochMinutes - draft.startEpochMinutes, 60)
        XCTAssertEqual(draft.location, "茶馆")
        XCTAssertEqual(draft.source, .rules)
        XCTAssertEqual(draft.notes, "明天下午3点在茶馆喝茶")
    }

    func testRulesExtractorRollsAPastTimeToTomorrow() async {
        // At 16:00 a mention of 「今天下午3点」 cannot mean today any more.
        let now = localDate(day: 10, hour: 16)
        let draft = await PopopxCalendarDraftExtractor.extract(
            from: "今天下午3点喝茶",
            now: now,
            complete: { _ in nil }
        )
        XCTAssertEqual(draft?.startEpochMinutes, PopopxCalendarCivilTime.epochMinutes(localDate(day: 11, hour: 15)))
    }

    func testRulesExtractorReadsHalfHours() {
        let dayStart = PopopxCalendarCivilTime.startOfDay(epochMinutes: PopopxCalendarCivilTime.epochMinutes(localDate(hour: 9)))
        let draft = PopopxCalendarDraftExtractor.rulesDraft(from: "明天9点半开会半小时", dayStart: dayStart, minuteOfDay: 9 * 60)
        XCTAssertEqual(draft?.startEpochMinutes, dayStart + popopxEcoMinutesPerDay + 9 * 60 + 30)
        XCTAssertEqual((draft?.endEpochMinutes ?? 0) - (draft?.startEpochMinutes ?? 0), 30)
    }

    func testExtractionWithoutAClockTimeReturnsNil() async {
        let draft = await PopopxCalendarDraftExtractor.extract(from: "晚上一起吃饭吗？", now: localDate(hour: 9), complete: { _ in nil })
        XCTAssertNil(draft, "a question with no time is not a scheduling request")
    }

    func testModelJSONBecomesTheDraftAndBadJSONFallsBackToRules() async {
        let now = localDate(day: 10, hour: 9)
        let json = #"{"title":"项目评审","start":"2026-12-11T10:00","end":"2026-12-11T11:00","location":"3 楼会议室","notes":"带原型"}"#
        let assisted = await PopopxCalendarDraftExtractor.extract(from: "明天十点评审", now: now, complete: { _ in json })
        XCTAssertEqual(assisted?.source, .assistant)
        XCTAssertEqual(assisted?.title, "项目评审")
        XCTAssertEqual(assisted?.location, "3 楼会议室")
        XCTAssertEqual(assisted?.startEpochMinutes, PopopxCalendarCivilTime.epochMinutes(localDate(day: 11, hour: 10)))

        // Prose instead of JSON must not become a card; the rules pass answers instead.
        let fallback = await PopopxCalendarDraftExtractor.extract(
            from: "明天下午3点开会",
            now: now,
            complete: { _ in "好的，我给你安排在明天下午三点。" }
        )
        XCTAssertEqual(fallback?.source, .rules)
        XCTAssertEqual(fallback?.startEpochMinutes, PopopxCalendarCivilTime.epochMinutes(localDate(day: 11, hour: 15)))

        // A structured answer outside the 8-day window is a hallucination, not a draft.
        let tooFar = #"{"title":"翻新","start":"2030-01-01T10:00","end":"2030-01-01T11:00"}"#
        let rejected = await PopopxCalendarDraftExtractor.extract(from: "明天下午3点开会", now: now, complete: { _ in tooFar })
        XCTAssertEqual(rejected?.source, .rules)
    }

    // MARK: Confirmation gate

    func testOnlyTheConfirmedDraftProducesAWrite() async {
        let mock = PopopxMockCalendarAccess(granted: true)
        let bridge = PopopxLocalCalendarBridge(calendar: mock, defaults: defaults)
        bridge.setEnabled(true)

        let start = PopopxCalendarCivilTime.epochMinutes(localDate(day: 11, hour: 15))
        let gate = PopopxEcoConfirmGate()
        let pending = gate.propose(
            .create(
                title: "喝茶",
                start: PopopxEcoDateTime.fromEpochMinutes(start),
                end: PopopxEcoDateTime.fromEpochMinutes(start + 60),
                location: "茶馆",
                notes: "明天下午3点在茶馆喝茶"
            ),
            nowEpochMinutes: start - 1_440
        )

        XCTAssertNil(gate.confirm(id: 999, nowEpochMinutes: start - 1_440), "an unknown id must not write")
        guard let write = gate.confirm(id: pending.id, nowEpochMinutes: start - 1_439) else {
            return XCTFail("the confirmed card must yield the write")
        }
        XCTAssertEqual(
            write,
            .insert(title: "喝茶", startEpochMinutes: start, endEpochMinutes: start + 60, location: "茶馆", notes: "明天下午3点在茶馆喝茶")
        )
        let applied = await bridge.apply(write)
        XCTAssertTrue(applied)
        XCTAssertEqual(mock.applied, [write])
    }
}

// MARK: - Localization

/// Pins the calendar assistant to the shipped tables: every new key resolves in all 20 shipped
/// languages, the busy format keeps both placeholders, and zh-Hans speaks Chinese.
final class PopopxCalendarAssistantLocalizationTests: XCTestCase {

    private static let locales = [
        "ar", "bg", "cs", "de", "es", "fi", "fr", "hu", "it", "ja",
        "ko", "nl", "pl", "pt-BR", "ru", "th", "tr", "uk", "zh-Hans", "zh-Hant",
    ]

    private static let keys = [
        "Calendar helper on this phone",
        "Reads busy hours on this phone only. Event titles, places and guests never leave the calendar.",
        "Today's schedule brief",
        "%@–%@ busy",
        "Nothing is booked today.",
        "Calendar access is not granted.",
        "The calendar helper is off.",
        "Recognize schedule",
        "Add to Calendar",
        "Review the draft, then add it to your calendar.",
        "No time was found in this message.",
        "The event could not be saved.",
        "Event title",
        "Start time",
        "End time",
        "Event location",
        "Event notes",
        "Drafts use the on-device model only. With the calendar helper on, only busy hours join the prompt as local context; event details never leave this phone.",
    ]

    private func lproj(_ code: String) -> Bundle {
        let path = Bundle.main.path(forResource: code, ofType: "lproj")!
        return Bundle(path: path)!
    }

    private func text(_ key: String, in code: String) -> String {
        lproj(code).localizedString(forKey: key, value: nil, table: nil)
    }

    func testEveryKeyResolvesInEveryShippedLanguage() {
        for code in Self.locales {
            for key in Self.keys {
                let value = text(key, in: code)
                XCTAssertFalse(value.isEmpty, "empty \(code) value for \(key)")
                XCTAssertNotEqual(value, key, "untranslated \(code) key: \(key)")
            }
        }
    }

    func testBusyFormatKeepsBothPlaceholders() {
        for code in Self.locales {
            let value = text("%@–%@ busy", in: code)
            XCTAssertEqual(value.components(separatedBy: "%@").count - 1, 2, "\(code) must keep two %@ placeholders: \(value)")
        }
    }

    func testZhHansSpeaksChinese() {
        XCTAssertEqual(text("Calendar helper on this phone", in: "zh-Hans"), "本机日历日程辅助")
        XCTAssertEqual(text("Recognize schedule", in: "zh-Hans"), "识别日程")
        XCTAssertEqual(text("Add to Calendar", in: "zh-Hans"), "添加到日历")
        XCTAssertEqual(text("Today's schedule brief", in: "zh-Hans"), "今日日程简报")
        XCTAssertNotEqual(
            text("The calendar helper is off.", in: "zh-Hans"),
            "The calendar helper is off."
        )
    }
}
