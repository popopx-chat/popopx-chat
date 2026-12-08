//
//  PopopxAssistantIntentTests.swift
//  POPOPX (iOS)
//
//  Unit coverage for the behaviours the 2026-12-08 whisper-bar round fixed: the message-intent
//  grammar, the day window a clock-less calendar question reads, and the availability sentence.
//

import XCTest
@testable import POPOPX

final class PopopxAssistantMessageIntentTests: XCTestCase {
    func testSlashCommandParsesRecipientAndBody() {
        let intent = PopopxAssistantMessageIntent.parse("/发消息 张三：你好，明天见")
        XCTAssertEqual(intent?.recipient, "张三")
        XCTAssertEqual(intent?.body, "你好，明天见")
    }

    func testGiveVerbStripsTheSummonPrefix() {
        let intent = PopopxAssistantMessageIntent.parse("@助理 给李四发消息说晚上见")
        XCTAssertEqual(intent?.recipient, "李四")
        XCTAssertEqual(intent?.body, "晚上见")
    }

    func testEnglishFormParses() {
        let intent = PopopxAssistantMessageIntent.parse("send a message to Alice saying on my way")
        XCTAssertEqual(intent?.recipient, "Alice")
        XCTAssertEqual(intent?.body, "on my way")
    }

    func testHalfSentenceDoesNotParse() {
        XCTAssertNil(PopopxAssistantMessageIntent.parse("给张三发消息"))
        XCTAssertNil(PopopxAssistantMessageIntent.parse("/发消息"))
    }

    func testCalendarQuestionIsNotAMessageIntent() {
        XCTAssertNil(PopopxAssistantMessageIntent.parse("今天有什么安排"))
        XCTAssertNil(PopopxAssistantMessageIntent.parse("@助理 明天下午三点有空吗"))
    }
}

final class PopopxEcoDayQueryTests: XCTestCase {
    private let facts = PopopxEcoFacts(
        today: PopopxEcoDate(year: 2026, month: 12, day: 8),
        clockMinutes: 9 * 60
    )
    private let engine = PopopxDeterministicEngine()

    private func availability(_ text: String) -> (from: String, to: String)? {
        guard case let .getAvailability(from, to)? = engine.parse(input: text, facts: facts).suggestions().first else {
            return nil
        }
        return (from, to)
    }

    func testSlashQueryWithoutClockReadsTheWholeDay() {
        let window = availability("/查空闲")
        XCTAssertEqual(window?.from, "2026-12-08T00:00")
        XCTAssertEqual(window?.to, "2026-12-09T00:00")
    }

    func testTodayQuestionReadsTheWholeDay() {
        let window = availability("今天有什么安排")
        XCTAssertEqual(window?.from, "2026-12-08T00:00")
        XCTAssertEqual(window?.to, "2026-12-09T00:00")
    }

    func testTomorrowQuestionReadsTomorrow() {
        let window = availability("明天有什么安排")
        XCTAssertEqual(window?.from, "2026-12-09T00:00")
        XCTAssertEqual(window?.to, "2026-12-10T00:00")
    }

    func testClockQueryKeepsTheSpokenSpan() {
        let window = availability("明天下午三点有空吗")
        XCTAssertEqual(window?.from, "2026-12-09T15:00")
        XCTAssertEqual(window?.to, "2026-12-09T16:00")
    }

    /// The query vocabulary must not swallow a booking phrase: this parses as a create proposal.
    func testBookingPhraseStaysABooking() {
        let calls = engine.parse(input: "明天下午三点约个会", facts: facts).suggestions()
        guard case .proposeCreate? = calls.first else {
            return XCTFail("expected a create proposal, got \(calls)")
        }
    }
}

final class PopopxAvailabilityCopyTests: XCTestCase {
    func testEmptyBusySaysNothingBooked() {
        let answer = PopopxEcoAvailabilityAnswer(
            windowStartEpochMinutes: 0,
            windowEndEpochMinutes: 1440,
            busy: [],
            free: []
        )
        XCTAssertEqual(PopopxCopilotCopy.availabilityText(answer), PopopxCopilotCopy.scheduleEmpty)
    }

    func testIntervalsRenderAsWallClocks() {
        let midday = PopopxEcoDateTime(date: PopopxEcoDate(year: 2026, month: 12, day: 8), minuteOfDay: 0).epochMinutes
        let answer = PopopxEcoAvailabilityAnswer(
            windowStartEpochMinutes: midday,
            windowEndEpochMinutes: midday + 1440,
            busy: [PopopxEcoBusySlot(startEpochMinutes: midday + 540, endEpochMinutes: midday + 600)],
            free: [PopopxEcoBusySlot(startEpochMinutes: midday + 600, endEpochMinutes: midday + 720)]
        )
        let text = PopopxCopilotCopy.availabilityText(answer)
        XCTAssertTrue(text.contains("09:00"), text)
        XCTAssertTrue(text.contains("10:00"), text)
        XCTAssertTrue(text.contains("12:00"), text)
    }
}
