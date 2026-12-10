import CryptoKit
import XCTest
@testable import POPOPX

/// Pins the zero-HealthKit brief contract: Shortcut values are filtered field-by-field, the
/// deep link speaks exactly the dialect `PopopxHealthBriefTemplate.link` prints, briefs are
/// sealed with AES-256-GCM (the raw file must not contain the plaintext metrics), and the
/// sealed shelf dies inside Panic Wipe like every other memory in `PopopxPersonalMemoryStore`.
final class PopopxHealthBriefTests: XCTestCase {

    /// 2027-01-15T08:00:00Z — the same instant the PECS fixtures pin, so day strings read back
    /// as "2027-01-15".
    private let fixedNow = Date(timeIntervalSince1970: 1_800_000_000)

    private let key = SymmetricKey(size: .bits256)
    private var directory: URL!
    private var store: PopopxPersonalMemoryStore!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-health-brief-\(UUID().uuidString)", isDirectory: true)
        store = PopopxPersonalMemoryStore(directory: directory, key: key)
    }

    override func tearDownWithError() throws {
        if let directory {
            try? FileManager.default.removeItem(at: directory)
        }
    }

    private func makeCenter(
        narrator: PopopxHealthBriefCenter.Narrator? = nil,
        now stamp: Date? = nil
    ) -> PopopxHealthBriefCenter {
        let date = stamp ?? fixedNow
        return PopopxHealthBriefCenter(store: store, narrator: narrator, now: { date })
    }

    // MARK: - Validation

    func testNormalizationDropsOutOfRangeFieldsOneByOne() throws {
        let metrics = try PopopxHealthBriefInput(steps: -5, restingHeartRate: 300, sleepMinutes: 452)
            .normalized(now: fixedNow)
        XCTAssertNil(metrics.steps)
        XCTAssertNil(metrics.restingHeartRate)
        XCTAssertEqual(metrics.sleepMinutes, 452)
        XCTAssertEqual(metrics.day, "2027-01-15")

        // Boundaries are inclusive.
        let edges = try PopopxHealthBriefInput(steps: 200_000, restingHeartRate: 20, sleepMinutes: 1_440)
            .normalized(now: fixedNow)
        XCTAssertEqual(edges.steps, 200_000)
        XCTAssertEqual(edges.restingHeartRate, 20)
        XCTAssertEqual(edges.sleepMinutes, 1_440)

        // Just past the edges every field is dropped, so the whole import has nothing to seal.
        XCTAssertThrowsError(
            try PopopxHealthBriefInput(steps: 200_001, restingHeartRate: 221, sleepMinutes: 1_441)
                .normalized(now: fixedNow)
        ) { error in
            XCTAssertEqual(error as? PopopxHealthBriefError, .noUsableValues)
        }
    }

    func testNormalizationRejectsWhenNothingUsable() {
        XCTAssertThrowsError(try PopopxHealthBriefInput().normalized(now: fixedNow)) { error in
            XCTAssertEqual(error as? PopopxHealthBriefError, .noUsableValues)
        }
        XCTAssertThrowsError(
            try PopopxHealthBriefInput(steps: -1, restingHeartRate: 5, sleepMinutes: 5_000)
                .normalized(now: fixedNow)
        ) { error in
            XCTAssertEqual(error as? PopopxHealthBriefError, .noUsableValues)
        }
    }

    func testDayParsingAcceptsBareAndISODatesAndFallsBackToToday() throws {
        let bare = try PopopxHealthBriefInput(steps: 1, dateString: "2026-12-05").normalized(now: fixedNow)
        XCTAssertEqual(bare.day, "2026-12-05")

        let iso = try PopopxHealthBriefInput(steps: 1, dateString: "2026-12-05T22:10:00Z").normalized(now: fixedNow)
        XCTAssertEqual(iso.day, "2026-12-05")

        let garbage = try PopopxHealthBriefInput(steps: 1, dateString: "yesterday").normalized(now: fixedNow)
        XCTAssertEqual(garbage.day, "2027-01-15", "an unparseable date must cost the date, not the metrics")
        XCTAssertEqual(garbage.steps, 1)
    }

    // MARK: - Deep link

    func testTemplateLinkRoundTripsThroughTheParser() {
        let url = URL(string: PopopxHealthBriefTemplate.link)
        XCTAssertNotNil(url)
        XCTAssertEqual(PopopxHealthBriefInput(deepLink: url!), PopopxHealthBriefTemplate.input)
    }

    func testDeepLinkCarriesOptionalDate() {
        let url = URL(string: "popopx://health-brief?steps=1&dateString=2026-12-05")
        XCTAssertEqual(PopopxHealthBriefInput(deepLink: url!)?.dateString, "2026-12-05")
    }

    func testDeepLinkRejectsMalformedLinks() {
        let bad = [
            "https://health-brief?steps=1",                  // wrong scheme
            "popopx://link-device?steps=1",                  // wrong host
            "popopx://health-brief?steps=1&sig=x",           // unknown key
            "popopx://health-brief?steps=1&steps=2",         // duplicate key
            "popopx://health-brief?steps=1#fragment",        // fragment
            "popopx://health-brief/v1?steps=1",              // non-empty path
            "popopx://health-brief?steps=abc",               // non-numeric
            "popopx://health-brief?steps=1.5",               // non-integer
            "popopx://health-brief?restingHeartRate=56.5",   // non-integer
            "popopx://health-brief?dateString=2026-12-05",   // date without any metric
            "popopx://health-brief",                         // nothing at all
        ]
        for text in bad {
            XCTAssertNil(PopopxHealthBriefInput(deepLink: URL(string: text)!), "should reject: \(text)")
        }
    }

    @MainActor
    func testRouterConsumesOnlyItsOwnSchemeAndHost() {
        let router = PopopxHealthBriefLinkRouter(center: makeCenter())
        XCTAssertFalse(router.handleURLOpen(URL(string: "https://health-brief?steps=1")!))
        XCTAssertFalse(router.handleURLOpen(URL(string: "popopx://link-device?steps=1")!))
        XCTAssertFalse(router.handleURLOpen(URL(string: "popopx://health-brief?steps=abc")!))
        XCTAssertTrue(router.handleURLOpen(URL(string: PopopxHealthBriefTemplate.link)!))
    }

    // MARK: - Sealing at rest

    func testBriefIsEncryptedAtRestAndRoundTrips() async throws {
        let center = makeCenter()
        let brief = try await center.generate(PopopxHealthBriefTemplate.input)

        XCTAssertEqual(brief.steps, 8_123)
        XCTAssertEqual(brief.restingHeartRate, 56)
        XCTAssertEqual(brief.sleepMinutes, 452)
        XCTAssertEqual(brief.day, "2027-01-15")
        XCTAssertEqual(brief.source, .rules)

        let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        XCTAssertEqual(files.count, 1)
        XCTAssertEqual(files.first?.pathExtension, "mem")

        // The sealed file is ciphertext: neither the metrics nor the composed prose may appear.
        let raw = try Data(contentsOf: files[0])
        let rawString = String(decoding: raw, as: UTF8.self)
        XCTAssertFalse(rawString.contains("8123"))
        XCTAssertFalse(rawString.contains("Good morning"))
        XCTAssertFalse(rawString.contains("早安"))

        XCTAssertEqual(try center.history(), [brief])
    }

    func testHistoryIsNewestFirstAndPurgeTouchesOnlyTheHealthShelf() async throws {
        let older = makeCenter(now: fixedNow)
        let newer = makeCenter(now: fixedNow.addingTimeInterval(60))

        let first = try await older.generate(PopopxHealthBriefInput(steps: 100))
        let second = try await newer.generate(PopopxHealthBriefInput(steps: 200))
        try store.remember("private note", scope: .personal)

        XCTAssertEqual(try newer.history().map(\.steps), [200, 100])
        XCTAssertEqual(try newer.latest()?.id, second.id)

        XCTAssertEqual(try newer.purge(), 2)
        XCTAssertTrue(try newer.history().isEmpty)
        XCTAssertEqual(try store.recall(.personal), ["private note"], "the personal shelf must survive")
        XCTAssertNotEqual(first.id, second.id)
    }

    func testPanicWipeErasesHealthBriefs() async throws {
        let center = makeCenter()
        _ = try await center.generate(PopopxHealthBriefTemplate.input)
        XCTAssertFalse(try center.history().isEmpty)

        let erased = try await store.panicWipePurge()
        XCTAssertFalse(erased.isEmpty)

        XCTAssertTrue(try center.history().isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
    }

    // MARK: - Composer

    private func lproj(_ code: String) -> Bundle {
        let path = Bundle.main.path(forResource: code, ofType: "lproj")!
        return Bundle(path: path)!
    }

    func testComposerZhThresholdsAndAdvice() {
        let zh = lproj("zh-Hans")
        let high = PopopxHealthBriefComposer.compose(
            PopopxHealthBriefMetrics(day: "2026-12-05", steps: 12_000, restingHeartRate: 55, sleepMinutes: 470),
            bundle: zh
        )
        XCTAssertTrue(high.text.contains("已达到活跃目标"))
        XCTAssertTrue(high.text.contains("恢复状态不错"))
        XCTAssertTrue(high.text.contains("7 小时 50 分"))
        XCTAssertTrue(high.text.contains("保持这个节奏"))
        XCTAssertEqual(high.dialog, "本地健康简报已生成并加密保存。")

        let low = PopopxHealthBriefComposer.compose(
            PopopxHealthBriefMetrics(day: "2026-12-05", steps: 2_000, restingHeartRate: 90, sleepMinutes: 300),
            bundle: zh
        )
        XCTAssertTrue(low.text.contains("比平日略少"))
        XCTAssertTrue(low.text.contains("略偏高"))
        XCTAssertTrue(low.text.contains("明显偏少"))
        XCTAssertTrue(low.text.contains("今天优先补觉"))
    }

    func testComposerEnThresholdsAndSleepFormatting() {
        let en = lproj("en")
        let zh = lproj("zh-Hans")
        let high = PopopxHealthBriefComposer.compose(
            PopopxHealthBriefMetrics(day: "2026-12-05", steps: 12_000, restingHeartRate: 55, sleepMinutes: 470),
            bundle: en
        )
        XCTAssertTrue(high.text.contains("Steps: 12000"))
        XCTAssertTrue(high.text.contains("recovery looks good"))
        XCTAssertTrue(high.text.contains("7 h 50 min"))
        XCTAssertEqual(high.dialog, "Local health brief sealed on this phone.")

        XCTAssertEqual(PopopxHealthBriefComposer.sleepText(minutes: 452, bundle: zh), "7 小时 32 分")
        XCTAssertEqual(PopopxHealthBriefComposer.sleepText(minutes: 480, bundle: zh), "8 小时")
        XCTAssertEqual(PopopxHealthBriefComposer.sleepText(minutes: 45, bundle: zh), "45 分钟")
        XCTAssertEqual(PopopxHealthBriefComposer.sleepText(minutes: 452, bundle: en), "7 h 32 min")
        XCTAssertEqual(PopopxHealthBriefComposer.sleepText(minutes: 480, bundle: en), "8 h")
        XCTAssertEqual(PopopxHealthBriefComposer.sleepText(minutes: 45, bundle: en), "45 min")
    }

    // MARK: - Narrator seam

    func testNarratorRefinesWhenAvailableAndFallsBackWhenSilent() async throws {
        let refined = makeCenter(narrator: { _, _ in "REFINED CARD" })
        let assisted = try await refined.generate(PopopxHealthBriefInput(steps: 9_000))
        XCTAssertEqual(assisted.text, "REFINED CARD")
        XCTAssertEqual(assisted.source, .assistant)

        let silent = makeCenter(narrator: { _, _ in "   " })
        let rules = try await silent.generate(PopopxHealthBriefInput(steps: 9_000))
        XCTAssertEqual(rules.source, .rules)
        XCTAssertTrue(rules.text.contains("9000"), "the rules text always carries the metrics")
    }

    func testNarrationPromptCarriesLanguageAndDraft() {
        let prompt = PopopxHealthBriefCenter.narrationPrompt(draft: "DRAFT TEXT", language: .zh)
        XCTAssertTrue(prompt.contains("Simplified Chinese"))
        XCTAssertTrue(prompt.contains("DRAFT TEXT"))
        let english = PopopxHealthBriefCenter.narrationPrompt(draft: "DRAFT TEXT", language: .en)
        XCTAssertTrue(english.contains("English"))
    }
}

/// Pins the health-brief surface to the shipped localization tables: the Discover entry and
/// the generated brief copy must resolve in every shipped language, never falling back to the
/// English key, with “Apple Watch” kept as the proper noun.
final class PopopxHealthBriefLocalizationTests: XCTestCase {

    private static let locales = [
        "ar", "bg", "cs", "de", "es", "fi", "fr", "hu", "it", "ja",
        "ko", "nl", "pl", "pt-BR", "ru", "th", "tr", "uk", "zh-Hans", "zh-Hant",
    ]

    private func lproj(_ code: String) -> Bundle {
        let path = Bundle.main.path(forResource: code, ofType: "lproj")!
        return Bundle(path: path)!
    }

    private func text(_ key: String, in code: String) -> String {
        lproj(code).localizedString(forKey: key, value: nil, table: nil)
    }

    func testEntryTitleIsTranslatedInEveryShippedLanguage() {
        let key = "Apple Watch morning brief"
        for code in Self.locales {
            let value = text(key, in: code)
            XCTAssertNotEqual(value, key, "title still English in \(code)")
            XCTAssertFalse(value.isEmpty, "empty title in \(code)")
            XCTAssertTrue(value.contains("Apple Watch"), "proper noun dropped in \(code): \(value)")
        }
    }

    func testZhHansDiscoverSurfaceCarriesNoBareEnglish() {
        let title = text("Apple Watch morning brief", in: "zh-Hans")
        XCTAssertEqual(title, "Apple Watch 晨间健康简报")
        let surfaceKeys = [
            "Nothing is collected in the background — your Shortcut triggers one local read; everything stays on this phone.",
            "No background health reads, ever",
            "Latest brief",
            "Sealed on this phone",
            "No brief yet",
            "Steps",
            "Resting heart rate",
            "Sleep",
            "On-device advice",
            "Open Shortcuts",
            "Weekly trend",
            "Erase all health records",
            "Cancel",
        ]
        for key in surfaceKeys {
            let value = text(key, in: "zh-Hans")
            XCTAssertFalse(value.isEmpty, "empty zh-Hans value for \(key)")
            XCTAssertNotEqual(value, key, "untranslated zh-Hans surface: \(key)")
        }
    }

    func testZhHansGeneratedBriefSpeaksChinese() {
        let zh = lproj("zh-Hans")
        let composed = PopopxHealthBriefComposer.compose(
            PopopxHealthBriefMetrics(day: "2026-12-05", steps: 12_000, restingHeartRate: 55, sleepMinutes: 470),
            bundle: zh
        )
        for fragment in [
            "早安", "已达到活跃目标", "步数 12000",
            "恢复状态不错", "静息心率 55 bpm", "睡眠 7 小时 50 分", "保持这个节奏",
        ] {
            XCTAssertTrue(composed.text.contains(fragment), "missing \(fragment) in:\n\(composed.text)")
        }
        XCTAssertFalse(composed.text.contains("Good morning"), "the English key leaked into the zh brief")
        XCTAssertEqual(composed.dialog, "本地健康简报已生成并加密保存。")
    }

    func testZhHansTrendSummarySpeaksChinese() {
        let zh = lproj("zh-Hans")
        let briefs = [
            briefFixture(day: "2027-01-13", steps: 1_000, heart: 50, sleep: 400),
            briefFixture(day: "2027-01-14", steps: 2_000, heart: 60, sleep: 420),
            briefFixture(day: "2027-01-15", steps: 3_000, heart: 70, sleep: 440),
        ]
        let summary = PopopxHealthTrendAnalyzer.rulesSummary(briefs, bundle: zh)
        XCTAssertEqual(
            summary?.text,
            "最近 3 天的本地简报（2027-01-13 至 2027-01-15）：平均步数 2000，平均静息心率 60 bpm，"
                + "平均睡眠 7 小时。与最早一天相比，步数增加 2000，静息心率增加 20 bpm，睡眠增加 40 分钟。"
        )
    }

    private func briefFixture(
        day: String,
        steps: Int? = nil,
        heart: Int? = nil,
        sleep: Int? = nil
    ) -> PopopxHealthBrief {
        PopopxHealthBrief(
            id: day,
            createdAt: Date(timeIntervalSince1970: 1_800_000_000),
            day: day,
            steps: steps,
            restingHeartRate: heart,
            sleepMinutes: sleep,
            text: "text",
            dialog: "dialog",
            source: .rules,
            language: "en"
        )
    }
}
