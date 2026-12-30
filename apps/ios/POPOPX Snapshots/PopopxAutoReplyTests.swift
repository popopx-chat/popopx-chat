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
import UIKit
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
        let history = [
            PopopxAutoReplyHistoryLine(text: "在吗", fromOwner: false),
            PopopxAutoReplyHistoryLine(text: "在的", fromOwner: true)
        ]
        let prompt = PopopxAutoReplyComposer.prompt(incoming: "明天见", history: history, settings: settings)
        XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.roleLine(.friend)))
        XCTAssertTrue(prompt.contains("Extra instructions from the owner: 称呼对方为 王工"))
        XCTAssertTrue(prompt.contains("- 保持简短"))
        XCTAssertTrue(prompt.contains("Never promise payments"))
        XCTAssertTrue(prompt.contains("对方（联系人）：在吗"))
        XCTAssertTrue(prompt.contains("我（机主）：在的"))
        XCTAssertTrue(prompt.contains("对方（联系人）刚发来的消息：明天见"))
        XCTAssertTrue(prompt.hasSuffix("我（机主）的回复："))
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
        XCTAssertTrue(prompt.hasSuffix("我（机主）的回复："))
    }

    /// The full template serves the larger tier (Qwen3 1.7B/4B), whose capacity carries a longer
    /// multi-turn memory; the compact Pocket tier keeps its own tighter window (see
    /// `PopopxAutoReplyContextWindowTests`). Directives 2026-12-11: 12–16 history lines.
    func testPromptKeepsTheBroadSixteenLineWindow() {
        let history = (1...20).map { PopopxAutoReplyHistoryLine(text: "line\($0)", fromOwner: false) }
        let prompt = PopopxAutoReplyComposer.prompt(incoming: "hi", history: history, settings: PopopxAutoReplySettings())
        XCTAssertFalse(prompt.contains("line1\n"))
        XCTAssertFalse(prompt.contains("line4\n"))
        XCTAssertTrue(prompt.contains("line5\n"))
        XCTAssertTrue(prompt.contains("line20"))
    }
}

// MARK: - Prompt anchoring (field report 2026-12-10)

/// The contact's invitation 「在茶馆喝茶，要不要一起来喝茶」 came back as the OWNER inviting the
/// contact to tea: Qwen3 1.7B read the unlabeled last line as a draft to endorse. These tests pin
/// the template contract that fixes it — every line carries its speaker, the anti-echo rule is
/// stated, and the prompt ends on the owner's reply anchor.
final class PopopxAutoReplyPromptAnchoringTests: XCTestCase {
    func testEveryHistoryLineCarriesItsSpeakerTag() {
        let history = [
            PopopxAutoReplyHistoryLine(text: "周六有空吗", fromOwner: true),
            PopopxAutoReplyHistoryLine(text: "有空呀", fromOwner: false)
        ]
        let prompt = PopopxAutoReplyComposer.prompt(incoming: "那明天呢", history: history, settings: PopopxAutoReplySettings())
        XCTAssertTrue(prompt.contains("我（机主）：周六有空吗"))
        XCTAssertTrue(prompt.contains("对方（联系人）：有空呀"))
        // A bare, unlabeled copy of a history line must not appear anywhere in the prompt.
        XCTAssertFalse(prompt.contains("\n周六有空吗"))
        XCTAssertFalse(prompt.contains("\n有空呀"))
    }

    func testTeaInvitationPromptPinsTheAntiEchoContractAndReplyAnchor() {
        let history = [PopopxAutoReplyHistoryLine(text: "今天出来玩吗", fromOwner: false)]
        let prompt = PopopxAutoReplyComposer.prompt(
            incoming: "在茶馆喝茶，要不要一起来喝茶",
            history: history,
            settings: PopopxAutoReplySettings()
        )
        // The contact's line is labeled as the contact's and is the last thing before the anchor.
        XCTAssertTrue(prompt.contains("对方（联系人）刚发来的消息：在茶馆喝茶，要不要一起来喝茶"))
        XCTAssertTrue(prompt.hasSuffix("我（机主）的回复："))
        // Role split is stated before the rules run.
        XCTAssertTrue(prompt.contains("two different people. Never switch roles"))
        // The anti-echo rule names the exact failure mode from the field report.
        XCTAssertTrue(prompt.contains("Never repeat, paraphrase or mimic the contact's message"))
        XCTAssertTrue(prompt.contains("never invite the contact back"))
        // The no-thinking contract from the earlier round is still in force.
        XCTAssertTrue(prompt.contains("Do not reason out loud"))
    }

    func testLeadingAnchorEchoIsStrippedNotShipped() {
        XCTAssertEqual(PopopxAutoReplyComposer.stripLeadingAnchor("我（机主）的回复：好呀，几点？"), "好呀，几点？")
        XCTAssertEqual(PopopxAutoReplyComposer.stripLeadingAnchor("我（机主）：好呀"), "好呀")
        XCTAssertEqual(PopopxAutoReplyComposer.stripLeadingAnchor("好呀，几点？"), "好呀，几点？")
    }

    func testWhisperPromptSharesTheOwnerAnchorAndAntiParrotRule() {
        let prompt = PopopxLocalAIFreeChat.prompt(for: "帮我写一句问候", history: [])
        XCTAssertTrue(prompt.hasSuffix(PopopxAutoReplyComposer.ownerAnchorTag))
        XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.ownerTag + "帮我写一句问候"))
        XCTAssertTrue(prompt.contains("Never repeat, paraphrase or mimic the lines above"))
        XCTAssertTrue(prompt.contains("Never invent facts about the owner's calendar"))
    }

    // MARK: Injected clock and anti-hallucination rules (field report 2026-12-10 17:39)

    private func fixedNow() -> Date {
        Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 10, hour: 17, minute: 39))!
    }

    func testPromptCarriesTheInjectedClockAndAntiHallucinationRules() {
        let clockLine = "当前本机时间：2026-12-10（周四）17:39（下午）"
        let prompt = PopopxAutoReplyComposer.prompt(
            incoming: "明天喝茶",
            history: [],
            settings: PopopxAutoReplySettings(),
            now: fixedNow()
        )
        XCTAssertTrue(prompt.contains(clockLine), "the prompt must carry the formatted system clock")
        XCTAssertTrue(prompt.contains("Time awareness: the current local time line above is authoritative"))
        XCTAssertTrue(prompt.contains("already in the past"), "past moments must be off-limits")
        XCTAssertTrue(prompt.contains("next 3 pm is tomorrow"))
        XCTAssertTrue(prompt.contains("Never invent specific times, places or commitments"))
        XCTAssertTrue(prompt.contains("do not name a venue or a clock time of your own"))

        // The whisper bar's draft prompt carries the same clock — both drafters share one anchor.
        let whisper = PopopxLocalAIFreeChat.prompt(for: "帮我看看明天", history: [], now: fixedNow())
        XCTAssertTrue(whisper.contains(clockLine))
        XCTAssertTrue(whisper.contains("never invent specific times, places or commitments"))
    }

    func testTeaScenarioAt1739KeepsTimeContextAndBansInventedPlaces() {
        // The field failure verbatim: the owner proposed tea tomorrow, the contact asked where
        // and when, and the draft answered "today 3 pm" at a tea house nobody had named.
        let history = [PopopxAutoReplyHistoryLine(text: "明天喝茶", fromOwner: true)]
        let prompt = PopopxAutoReplyComposer.prompt(
            incoming: "去哪里喝茶？几点？",
            history: history,
            settings: PopopxAutoReplySettings(),
            now: fixedNow()
        )
        XCTAssertTrue(prompt.contains("当前本机时间：2026-12-10（周四）17:39（下午）"))
        XCTAssertTrue(prompt.contains("我（机主）：明天喝茶"))
        XCTAssertTrue(prompt.contains("对方（联系人）刚发来的消息：去哪里喝茶？几点？"))
        XCTAssertTrue(prompt.contains("already in the past"))
        XCTAssertTrue(prompt.contains("Never invent specific times, places or commitments"))
        XCTAssertTrue(prompt.hasSuffix(PopopxAutoReplyComposer.ownerAnchorTag), "the anchor must stay last")
    }
}

// MARK: - Parrot guard (field report 2026-12-10)

final class PopopxParrotGuardTests: XCTestCase {
    private let question = "明天上午你几点有时间？"

    func testTheFieldReportDraftIsIntercepted() {
        XCTAssertTrue(
            PopopxParrotGuard.intercepts("明天上午你几点有时间？我来给你点。", echoing: question),
            "the sentence came back whole with a tail bolted on"
        )
    }

    func testAnEchoBehindAnInterjectionIsIntercepted() {
        XCTAssertTrue(
            PopopxParrotGuard.intercepts("好的，明天上午你几点有时间？我看看。", echoing: question)
        )
    }

    func testSeventyPercentOverlapIsTheBoundary() {
        // Ten characters after folding: seven survived contiguously → hit, six → pass.
        XCTAssertTrue(PopopxParrotGuard.intercepts("明天上午你几点", echoing: question), "7/10 hits the 70 % line")
        XCTAssertFalse(PopopxParrotGuard.intercepts("明天上午你几", echoing: question), "6/10 stays under it")
    }

    func testShortMessagesOnlyFlagOnAnExactEcho() {
        XCTAssertTrue(
            PopopxParrotGuard.intercepts("好", echoing: "好"),
            "an exact echo flags at any length — answering 「好」 with 「好」 is a parrot"
        )
        XCTAssertFalse(
            PopopxParrotGuard.intercepts("好的，明天三点见。", echoing: "明天三点见？"),
            "agreeing with a short proposal naturally repeats most of it"
        )
        XCTAssertFalse(PopopxParrotGuard.intercepts("明天上午十点见。", echoing: "明天上午见？"))
        XCTAssertFalse(PopopxParrotGuard.intercepts("好的，明天见。", echoing: "好"))
    }

    func testTheEightCharacterFloorGuardsThePrefixRule() {
        // The same reply shape, on peers that differ only in one character's length.
        XCTAssertFalse(
            PopopxParrotGuard.intercepts("明天上午你几点有时间？", echoing: "明天上午你几点"),
            "a 7-character peer only flags on an exact echo"
        )
        XCTAssertTrue(
            PopopxParrotGuard.intercepts("明天上午你几点有时间？", echoing: "明天上午你几点有"),
            "an 8-character peer gets the full prefix rule"
        )
    }

    func testLegitimateRepliesPass() {
        XCTAssertFalse(PopopxParrotGuard.intercepts("我上午十点以后都有空。", echoing: question))
        XCTAssertFalse(
            PopopxParrotGuard.intercepts("I am free after 10.", echoing: "Are you free tomorrow morning?")
        )
        XCTAssertFalse(
            PopopxParrotGuard.intercepts("在的，怎么了？", echoing: "在吗"),
            "a short greeting is not a sentence to parrot"
        )
    }

    func testEnglishPrefixIsIntercepted() {
        XCTAssertTrue(
            PopopxParrotGuard.intercepts(
                "Are you free tomorrow morning? Let me check.",
                echoing: "Are you free tomorrow morning?"
            )
        )
    }

    func testRetryShipsTheSecondDraftWhenItIsClean() async {
        var flags: [Bool] = []
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: question) { isRetry in
            flags.append(isRetry)
            return isRetry ? "我上午十点以后都有空。" : "明天上午你几点有时间？我来给你点。"
        }
        XCTAssertEqual(draft, "我上午十点以后都有空。")
        XCTAssertEqual(flags, [false, true], "exactly one fast retry, and it knows it is the retry")
    }

    func testTheRetryCompletionPrependsTheCorrectiveHint() {
        let completion = PopopxLocalAICompletion(prompt: "P", compactPrompt: "C", maxTokens: 220)
        let retry = PopopxAutoReplyComposer.retryCompletion(completion, incoming: question)
        let hint = PopopxParrotGuard.retryHint(incoming: question)
        XCTAssertTrue(hint.contains("不要重复对方的问句"), "the hint names the fix")
        XCTAssertEqual(retry.prompt, hint + "P")
        XCTAssertEqual(retry.compactPrompt, hint + "C", "the hint goes to the compact variant too")
        XCTAssertEqual(retry.maxTokens, 220)

        let bare = PopopxLocalAICompletion(prompt: "P", maxTokens: 100)
        XCTAssertNil(
            PopopxAutoReplyComposer.retryCompletion(bare, incoming: "Are you free?").compactPrompt,
            "a compact-less completion stays compact-less"
        )
        XCTAssertTrue(
            PopopxParrotGuard.retryHint(incoming: "Are you free?").hasPrefix("Your previous draft"),
            "the hint follows the incoming language"
        )
    }

    func testTwoParrotsFallBackToTheDeterministicAcknowledgement() async {
        var calls = 0
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: question) { _ in
            calls += 1
            return "明天上午你几点有时间？我来给你点。"
        }
        XCTAssertEqual(draft, "收到，我稍后回复你。")
        XCTAssertEqual(calls, 2, "the retry budget is one, never a loop")
        XCTAssertFalse(PopopxParrotGuard.intercepts(draft ?? "", echoing: question), "the fallback itself must not parrot")
    }

    func testTheEnglishFallbackFollowsTheIncomingLanguage() async {
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: "Are you free tomorrow morning?") { _ in
            "Are you free tomorrow morning? Let me check."
        }
        XCTAssertEqual(draft, "Got it — I'll get back to you shortly.")
    }

    func testACleanFirstDraftShipsWithoutARetry() async {
        var calls = 0
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: question) { _ in
            calls += 1
            return "我上午十点以后都有空。"
        }
        XCTAssertEqual(draft, "我上午十点以后都有空。")
        XCTAssertEqual(calls, 1)
    }

    func testNoEngineMeansNoDraftAndNoRetry() async {
        var calls = 0
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: question) { _ in
            calls += 1
            return nil
        }
        XCTAssertNil(draft)
        XCTAssertEqual(calls, 1, "a missing engine cannot be retried into existence")
    }

    func testTheAnchorPrefixIsStrippedBeforeJudging() async {
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: question) { _ in
            "我：我上午十点以后都有空。"
        }
        XCTAssertEqual(draft, "我上午十点以后都有空。")
    }
}

// MARK: - Capacity-adaptive history window (directive 2026-12-11)

/// The compact tier reads 6–8 recent lines, freshly preferring the last 6 hours and letting at
/// most two cross-day (>12h) lines through; the broad tier keeps 12–16. The walk is newest-first,
/// so the 6-hour preference falls out of the cap whenever a live conversation fills it.
final class PopopxAutoReplyContextWindowTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 1_800_000_000)

    private func line(_ text: String, hoursAgo: Double? = nil, fromOwner: Bool = false) -> PopopxAutoReplyHistoryLine {
        PopopxAutoReplyHistoryLine(
            text: text,
            fromOwner: fromOwner,
            at: hoursAgo.map { now.addingTimeInterval(-$0 * 3600) }
        )
    }

    func testCompactWindowCapsAtTheEightNewestLines() {
        let history = (1...10).map { line("line\($0)", hoursAgo: Double(11 - $0) / 60) }
        let window = PopopxAutoReplyHistoryWindow.compact(history, now: now)
        XCTAssertEqual(window.map(\.text), (3...10).map { "line\($0)" }, "eight newest, chronological order")
    }

    func testCompactWindowDropsMidBandLinesOnceFreshOnesFillIt() {
        let history = [line("mid", hoursAgo: 8)] + (1...9).map { line("f\($0)", hoursAgo: Double(10 - $0) / 60) }
        let window = PopopxAutoReplyHistoryWindow.compact(history, now: now)
        XCTAssertEqual(window.count, 8)
        XCTAssertFalse(window.map(\.text).contains("mid"), "six-hour continuity wins while it fills the window")
        XCTAssertEqual(window.first?.text, "f2", "the oldest fresh line falls off first")
    }

    func testCompactWindowBackfillsAPausedThreadWithAtMostTwoCrossDayLines() {
        let history = [
            line("A", hoursAgo: 40), line("B", hoursAgo: 30),
            line("C", hoursAgo: 20), line("D", hoursAgo: 13),
            line("fresh", hoursAgo: 1)
        ]
        let window = PopopxAutoReplyHistoryWindow.compact(history, now: now)
        XCTAssertEqual(window.map(\.text), ["C", "D", "fresh"], "only the two cross-day lines nearest to now survive")
    }

    func testCompactWindowKeepsTimestampFreeLines() {
        let history = [
            line("n1"), line("n2"), line("n3"),
            line("f1", hoursAgo: 2), line("f2", hoursAgo: 1)
        ]
        let window = PopopxAutoReplyHistoryWindow.compact(history, now: now)
        XCTAssertEqual(window.count, 5, "a missing timestamp counts as fresh, never as stale")
    }

    func testBroadWindowKeepsSixteenLines() {
        let history = (1...20).map { line("line\($0)", hoursAgo: 0.01) }
        let window = PopopxAutoReplyHistoryWindow.broad(history)
        XCTAssertEqual(window.count, 16)
        XCTAssertEqual(window.first?.text, "line5")
        XCTAssertEqual(window.last?.text, "line20")
    }

    func testHygieneStripsTheAutoReplyMarker() {
        let raw = PopopxAutoReplyHistoryLine(
            text: "十点可以。\n\n[本机助理·自动应答]",
            fromOwner: true,
            at: now
        )
        let clean = PopopxAutoReplyHistoryWindow.hygienic(raw)
        XCTAssertEqual(clean?.text, "十点可以。")
        XCTAssertEqual(clean?.fromOwner, true)
        XCTAssertEqual(clean?.at, now, "the timestamp survives laundering")
    }

    func testHygieneDropsOldAutoRepliesCarryingCannedBoilerplate() {
        let raw = PopopxAutoReplyHistoryLine(
            text: "别怕，我来给你个轻松的建议。\n\n[本机助理·自动应答]",
            fromOwner: true
        )
        XCTAssertNil(
            PopopxAutoReplyHistoryWindow.hygienic(raw),
            "the model must not get to imitate its own old canned drafts"
        )
    }

    func testHygieneLeavesHumanLinesAndTheContactUntouched() {
        let human = PopopxAutoReplyHistoryLine(text: "别怕，我在。", fromOwner: true)
        XCTAssertEqual(PopopxAutoReplyHistoryWindow.hygienic(human)?.text, "别怕，我在。")
        let contact = PopopxAutoReplyHistoryLine(text: "好的[本机助理·自动应答]", fromOwner: false)
        XCTAssertEqual(
            PopopxAutoReplyHistoryWindow.hygienic(contact)?.text, "好的[本机助理·自动应答]",
            "only our own marker-bearing lines are laundered"
        )
    }

    func testHygieneDropsABareMarkerLine() {
        let raw = PopopxAutoReplyHistoryLine(text: "\n\n[本机助理·自动应答]", fromOwner: true)
        XCTAssertNil(PopopxAutoReplyHistoryWindow.hygienic(raw))
    }
}

// MARK: - Natural voice guard (field report 2026-12-11)

final class PopopxNaturalVoiceGuardTests: XCTestCase {
    func testTheFieldReportCannedDraftIsIntercepted() {
        XCTAssertTrue(
            PopopxNaturalVoiceGuard.intercepts("10点怎么？我来给你个轻松的建议，别怕，我懂你。"),
            "the draft drifted into canned assistant boilerplate"
        )
    }

    func testNaturalRepliesPass() {
        XCTAssertFalse(PopopxNaturalVoiceGuard.intercepts("我上午十点以后都有空。"))
        XCTAssertFalse(PopopxNaturalVoiceGuard.intercepts("十点可以，在哪见？"))
        XCTAssertFalse(PopopxNaturalVoiceGuard.intercepts("Sounds good, see you at 10."))
    }

    func testEnglishCannedPhrasesAreIntercepted() {
        XCTAssertTrue(PopopxNaturalVoiceGuard.intercepts("Don't be afraid, I understand you."))
        XCTAssertTrue(PopopxNaturalVoiceGuard.intercepts("Let me give you a suggestion."))
    }

    func testGuardedDraftRetriesACannedDraftAndShipsTheCleanRetry() async {
        var flags: [Bool] = []
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: "10点如何") { isRetry in
            flags.append(isRetry)
            return isRetry ? "十点可以，在哪见？" : "10点怎么？我来给你个轻松的建议，别怕，我懂你。"
        }
        XCTAssertEqual(draft, "十点可以，在哪见？")
        XCTAssertEqual(flags, [false, true], "one corrective retry, exactly like the parrot lane")
    }

    func testTwoCannedDraftsFallBackToTheDeterministicAcknowledgement() async {
        var calls = 0
        let draft = await PopopxAutoReplyComposer.guardedDraft(incoming: "10点如何") { _ in
            calls += 1
            return "别怕，我懂你。"
        }
        XCTAssertEqual(draft, "收到，我稍后回复你。")
        XCTAssertEqual(calls, 2)
    }
}

// MARK: - Pocket frame (directive 2026-12-11)

/// The compact dual-role frame verbatim: one `[近期对话]` block the model continues as 「我：」,
/// the canned register banned in the header, the short absolute clock line, and history deduped
/// against the incoming turn.
final class PopopxPocketPromptFrameTests: XCTestCase {
    private func fixedNow() -> Date {
        Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 10, hour: 17, minute: 39))!
    }

    func testTheFrameCarriesTheVerbatimContract() throws {
        let history = [
            PopopxAutoReplyHistoryLine(text: "一会喝茶？", fromOwner: true),
            PopopxAutoReplyHistoryLine(text: "10点如何", fromOwner: false)
        ]
        let prompt = PopopxAutoReplyComposer.pocketPrompt(
            incoming: "10点如何",
            history: history,
            settings: PopopxAutoReplySettings(),
            now: fixedNow()
        )
        XCTAssertTrue(prompt.contains("你是「我」，用「专业助理」的真实自然口吻回复「对方」。结合近期对话直接回答，严禁重复或改写对方的话，严禁说「我来给你建议/别怕/我懂你」等套话，只输出1句简短自然的人话。"))
        XCTAssertTrue(prompt.contains("当前时间：2026-12-10 周四 17:39"))
        XCTAssertTrue(prompt.contains("不要编造具体时间、地点或承诺；不要透露任何隐私信息。"))
        XCTAssertTrue(prompt.contains("[近期对话]"))
        XCTAssertFalse(prompt.contains("[历史对话]"))
        XCTAssertFalse(prompt.contains("[最新消息]"))
        let block = try XCTUnwrap(prompt.range(of: "[近期对话]"))
        XCTAssertTrue(try XCTUnwrap(prompt.range(of: "我：一会喝茶？")).lowerBound > block.lowerBound)
        XCTAssertTrue(try XCTUnwrap(prompt.range(of: "对方：10点如何")).lowerBound > block.lowerBound)
        XCTAssertEqual(
            prompt.components(separatedBy: "对方：10点如何").count - 1, 1,
            "the incoming turn closes the block exactly once, not duplicated from history"
        )
        XCTAssertTrue(prompt.hasSuffix("我："), "the completion continues AS the owner")
    }

    func testTheFrameWindowsHistoryByTheCompactBudget() {
        let history = (1...10).map { i in
            PopopxAutoReplyHistoryLine(
                text: "line\(i)",
                fromOwner: false,
                at: fixedNow().addingTimeInterval(-Double(11 - i) * 60)
            )
        }
        let prompt = PopopxAutoReplyComposer.pocketPrompt(
            incoming: "新消息", history: history, settings: PopopxAutoReplySettings(), now: fixedNow()
        )
        XCTAssertFalse(prompt.contains("对方：line1\n"))
        XCTAssertFalse(prompt.contains("对方：line2\n"))
        XCTAssertTrue(prompt.contains("对方：line3\n"), "the compact window keeps the newest eight")
        XCTAssertTrue(prompt.hasSuffix("对方：新消息\n我："))
    }

    func testTheEnglishFrameMirrorsTheContract() {
        let prompt = PopopxAutoReplyComposer.pocketPrompt(
            incoming: "see you at 10?",
            history: [PopopxAutoReplyHistoryLine(text: "tea later?", fromOwner: true)],
            settings: PopopxAutoReplySettings(),
            now: fixedNow()
        )
        XCTAssertTrue(prompt.contains("You are \"me\", replying to \"them\" as a professional assistant in a real, natural voice."))
        XCTAssertTrue(prompt.contains("Current time: 2026-12-10 Thu 17:39"))
        XCTAssertTrue(prompt.contains("[Recent conversation]"))
        XCTAssertTrue(prompt.contains("me: tea later?\nthem: see you at 10?\nme:"))
        XCTAssertTrue(prompt.hasSuffix("me:"))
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
    var facts: PopopxAutoReplyChatFacts? = PopopxAutoReplyChatFacts(
        recipientName: "张三",
        history: [PopopxAutoReplyHistoryLine(text: "上一条消息", fromOwner: false)]
    )
    var now = Date(timeIntervalSince1970: 1_800_000_000)

    lazy var coordinator = PopopxAutoReplyCoordinator(
        store: store,
        defaults: defaults,
        now: { [weak self] in self?.now ?? Date() },
        facts: { [weak self] _ in self?.facts },
        membership: { [weak self] in self?.membership ?? false },
        generator: { [weak self] _, _, _, _, _, _ in
            // The seam is @Sendable and runs off the main actor by contract (detached utility);
            // hop back to read the harness's canned answer.
            await MainActor.run { self?.generated }
        },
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

// MARK: - Inference isolation (2026-12-10 field report)

/// A tiny lock-protected recorder the @Sendable generator seams can write to from any executor.
private final class PopopxIsolationLog: @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String] = []
    func append(_ value: String) {
        lock.lock()
        values.append(value)
        lock.unlock()
    }
    var snapshot: [String] {
        lock.lock()
        defer { lock.unlock() }
        return values
    }
}

/// A one-way async gate the test opens by hand: the first generation parks inside it, so "a turn
/// is in flight" is a fact instead of a sleep-length guess (the first draft of these tests raced
/// a loaded simulator and went red for timing, not for behavior).
private final class PopopxAsyncGate: @unchecked Sendable {
    private let lock = NSLock()
    private var opened = false
    private var parked: [CheckedContinuation<Void, Never>] = []
    func wait() async {
        await withCheckedContinuation { continuation in
            lock.lock()
            if opened {
                lock.unlock()
                continuation.resume()
            } else {
                parked.append(continuation)
                lock.unlock()
            }
        }
    }
    func open() {
        lock.lock()
        opened = true
        let waiting = parked
        parked = []
        lock.unlock()
        for continuation in waiting { continuation.resume() }
    }
}

/// Field report (2026-12-10): with the MNN engine enabled, send status, incoming messages and
/// read receipts stalled for the whole model turn — chat events shared the main actor with a
/// multi-second generation. Requirement: the chat event pipeline answers in milliseconds no
/// matter how slow inference is, and a burst collapses to the newest line instead of queueing
/// one generation per message. The seams below block their executor the way the CPU bridge
/// blocks during a real turn.
final class PopopxAIEventPipelineIsolationTests: XCTestCase {
    private var suite = ""
    private var defaults: UserDefaults!
    private var store: PopopxAutoReplyStore!

    override func setUp() async throws {
        try await super.setUp()
        suite = "popopx.ai.pipeline.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        self.defaults = defaults
        var settings = PopopxAutoReplySettings()
        settings.quietEnabled = false
        store = await MainActor.run {
            let store = PopopxAutoReplyStore(defaults: defaults)
            store.settings = settings
            return store
        }
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suite)
        super.tearDown()
    }

    @MainActor
    private func makeCoordinator(
        staged: PopopxIsolationLog,
        generator: @escaping @Sendable (String, [PopopxAutoReplyHistoryLine], PopopxAutoReplySettings, String?, String?, Date) async -> String?
    ) -> PopopxAutoReplyCoordinator {
        PopopxAutoReplyCoordinator(
            store: store,
            defaults: defaults,
            // Noon on a fixed local date: the quiet window never silences the turn.
            now: { Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 8, hour: 12))! },
            facts: { _ in PopopxAutoReplyChatFacts(recipientName: "张三", history: []) },
            membership: { true },
            generator: generator,
            sender: { _, _ in .sent },
            stage: { suggestion in staged.append(suggestion.body) }
        )
    }

    /// Polls until the condition holds or the deadline passes; callers then assert the state they
    /// actually need, so a starved dispatch turns red instead of green.
    private func waitUntil(timeout: TimeInterval, _ condition: @escaping @Sendable () -> Bool) async {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition(), Date() < deadline {
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
    }

    /// A two-second blocking turn; every main-actor hop during it must stay under 50 ms.
    func testTwoSecondEngineNeverBlocksTheMainActor() async throws {
        // Hosted XCTest starts this suite shortly after launching the app, while
        // the main thread is still draining startup work. Let that tail settle
        // and prime MainActor before the generator and heartbeat window start.
        try await Task.sleep(nanoseconds: 500_000_000)
        await MainActor.run {}
        await MainActor.run {}
        let staged = PopopxIsolationLog()
        let calls = PopopxIsolationLog()
        let coordinator = await makeCoordinator(
            staged: staged,
            generator: { text, _, _, _, _, _ in
                calls.append(text)
                Thread.sleep(forTimeInterval: 2.0)
                return "慢引擎的回复"
            }
        )
        await coordinator.observeIncoming(contactId: 7, text: "在吗")
        // The turn must be in flight before the probe starts, or a green would be vacuous.
        await waitUntil(timeout: 3) { calls.snapshot.count == 1 }
        XCTAssertEqual(calls.snapshot.count, 1, "生成必须在探针开始前进入在飞态")

        var worst = 0.0
        let started = Date()
        while Date().timeIntervalSince(started) < 1.2 {
            let t0 = CFAbsoluteTimeGetCurrent()
            await MainActor.run {}
            worst = max(worst, CFAbsoluteTimeGetCurrent() - t0)
            try await Task.sleep(nanoseconds: 10_000_000)
        }

        XCTAssertLessThan(
            worst, 0.05,
            "端侧推理不得占用消息事件路径：主 actor 跳转最差 \(worst * 1000) ms（应 < 50 ms）"
        )
        // Isolation, not cancellation: the slow draft still lands once the turn finishes.
        await waitUntil(timeout: 4) { staged.snapshot == ["慢引擎的回复"] }
        XCTAssertEqual(staged.snapshot, ["慢引擎的回复"])
    }

    /// Instrument control: the probe above must be able to say RED. A synchronous 150 ms block on
    /// the main actor has to register as a >50 ms hop, otherwise the green above proves nothing.
    func testHeartbeatProbeDetectsMainActorBlocking() async throws {
        var worst = 0.0
        let started = Date()
        let blocker = Task { @MainActor in
            Thread.sleep(forTimeInterval: 0.15)
        }
        try await Task.sleep(nanoseconds: 20_000_000)
        while Date().timeIntervalSince(started) < 0.4 {
            let t0 = CFAbsoluteTimeGetCurrent()
            await MainActor.run {}
            worst = max(worst, CFAbsoluteTimeGetCurrent() - t0)
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        await blocker.value
        XCTAssertGreaterThan(worst, 0.05, "探针自证：主 actor 同步阻塞必须被量出 >50 ms，否则绿灯无意义")
    }

    /// A burst during generation collapses to the newest line: the in-flight result is discarded,
    /// exactly one extra generation runs, and only the newest draft stages.
    func testBurstDuringGenerationCollapsesToTheLatestLine() async throws {
        let staged = PopopxIsolationLog()
        let calls = PopopxIsolationLog()
        let gate = PopopxAsyncGate()
        let coordinator = await makeCoordinator(
            staged: staged,
            generator: { text, _, _, _, _, _ in
                calls.append(text)
                await gate.wait()
                return "R:\(text)"
            }
        )
        await coordinator.observeIncoming(contactId: 7, text: "第一条")
        // Deterministic "turn in flight": generation one parks in the gate while the burst lands.
        await waitUntil(timeout: 3) { calls.snapshot.count == 1 }
        XCTAssertEqual(calls.snapshot.count, 1, "爆发必须在生成在飞时发生")
        await coordinator.handle(contactId: 7, text: "第二条")
        await coordinator.handle(contactId: 7, text: "第三条")
        gate.open()

        await waitUntil(timeout: 4) { staged.snapshot == ["R:第三条"] }
        XCTAssertEqual(calls.snapshot, ["第一条", "第三条"], "在飞的一条 + 只追最新一条，中间消息合并")
        XCTAssertEqual(staged.snapshot, ["R:第三条"], "过期结果必须丢弃，正文来自最新消息")
    }
}

/// The tab badge must render a positive count or nothing — the field report saw "-1" when the
/// shared unread counter drifted one step negative.
@MainActor
final class PopopxTabBadgeClampTests: XCTestCase {
    func testBadgeClampsNegativeDriftAtZero() {
        XCTAssertEqual(MainTabView.tabBadgeCount(-1), 0)
        XCTAssertEqual(MainTabView.tabBadgeCount(0), 0)
        XCTAssertEqual(MainTabView.tabBadgeCount(3), 3)
    }
}

/// Tapping the bottom bar's Messages tab walks through the unread conversations and wraps; with
/// nothing unread the walk resets to the top (nil). The tab-bar probe reports only the bar's first
/// item — leftmost in LTR, rightmost in RTL — and ignores bar-wide background controls.
@MainActor
final class PopopxUnreadScrollCycleTests: XCTestCase {
    func testNoUnreadResetsToTheTop() {
        XCTAssertNil(PopopxUnreadScrollCycle.nextTarget(
            orderedIds: ["a", "b", "c"],
            unreadIds: [],
            lastTarget: "b"
        ))
    }

    func testFirstTapLandsOnTheTopmostUnreadRow() {
        XCTAssertEqual(PopopxUnreadScrollCycle.nextTarget(
            orderedIds: ["a", "b", "c", "d"],
            unreadIds: ["b", "d"],
            lastTarget: nil
        ), "b")
    }

    func testRepeatedTapsCycleThroughUnreadRowsInListOrder() {
        let ordered = ["a", "b", "c", "d"]
        let unread: Set<String> = ["b", "d"]
        var last: String?
        var visited: [String] = []
        for _ in 0..<4 {
            last = PopopxUnreadScrollCycle.nextTarget(orderedIds: ordered, unreadIds: unread, lastTarget: last)
            visited.append(last ?? "nil")
        }
        XCTAssertEqual(visited, ["b", "d", "b", "d"], "两条未读之间循环，不越界")
    }

    func testUnreadIdsOutsideTheVisibleOrderAreIgnored() {
        XCTAssertEqual(PopopxUnreadScrollCycle.nextTarget(
            orderedIds: ["a", "b"],
            unreadIds: ["hidden", "b"],
            lastTarget: nil
        ), "b")
    }

    func testLastTargetThatIsNoLongerUnreadRestartsAtTheTopUnread() {
        XCTAssertEqual(PopopxUnreadScrollCycle.nextTarget(
            orderedIds: ["a", "b", "c"],
            unreadIds: ["b", "c"],
            lastTarget: "a"
        ), "b")
    }

    func testSingleUnreadRowStaysTheTarget() {
        XCTAssertEqual(PopopxUnreadScrollCycle.nextTarget(
            orderedIds: ["a", "b"],
            unreadIds: ["a"],
            lastTarget: "a"
        ), "a")
    }

    private func makeTabBar(direction: UISemanticContentAttribute) -> UIView {
        let bar = UIView(frame: CGRect(x: 0, y: 0, width: 390, height: 49))
        bar.semanticContentAttribute = direction
        let background = UIControl(frame: bar.bounds)
        bar.addSubview(background)
        for index in 0..<5 {
            bar.addSubview(UIControl(frame: CGRect(x: CGFloat(index) * 78, y: 0, width: 78, height: 49)))
        }
        return bar
    }

    func testTabBarProbeTargetsOnlyTheFirstItem() {
        let bar = makeTabBar(direction: .forceLeftToRight)
        XCTAssertTrue(PopopxChatsTabTapProbe.Coordinator.isFirstItemTap(at: CGPoint(x: 39, y: 25), in: bar))
        XCTAssertTrue(PopopxChatsTabTapProbe.Coordinator.isFirstItemTap(at: CGPoint(x: 2, y: 2), in: bar))
        XCTAssertFalse(PopopxChatsTabTapProbe.Coordinator.isFirstItemTap(at: CGPoint(x: 79, y: 25), in: bar))
        XCTAssertFalse(PopopxChatsTabTapProbe.Coordinator.isFirstItemTap(at: CGPoint(x: 350, y: 25), in: bar))
    }

    func testTabBarProbeFollowsRightToLeftLayout() {
        let bar = makeTabBar(direction: .forceRightToLeft)
        XCTAssertTrue(PopopxChatsTabTapProbe.Coordinator.isFirstItemTap(at: CGPoint(x: 350, y: 25), in: bar))
        XCTAssertFalse(PopopxChatsTabTapProbe.Coordinator.isFirstItemTap(at: CGPoint(x: 39, y: 25), in: bar))
    }
}
