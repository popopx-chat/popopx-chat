//
//  PopopxHealthTrendAnalyzer.swift
//  POPOPX (iOS)
//
//  The multi-day half of the health brief feature. Input is the sealed shelf the brief already
//  writes; output is one paragraph. Three engines can produce it, strictly in ladder order:
//
//   1. Mac Node — a `healthSentinel` "report" command over the user's own node lane. The Mac
//      answers later as a conversation card, so this is a *dispatch* path with an honest
//      delivered/queued/failed toast, not a text source.
//   2. Apple / MNN — the router polishes the deterministic draft on this phone.
//   3. Rules — the deterministic draft itself, always available.
//
//  The draft is computed before any engine is asked, so a degraded ladder still shows real
//  numbers rather than an apology.
//

import Foundation

struct PopopxHealthTrend: Equatable, Sendable {
    let text: String
    let source: PopopxHealthBrief.Source
    /// nil means the rules engine wrote the text; otherwise the rung that polished it.
    let tier: PopopxLocalAITier?
    let days: Int
}

struct PopopxHealthTrendSummary: Equatable, Sendable {
    let text: String
    let days: Int
}

struct PopopxHealthTrendAnalyzer: Sendable {
    typealias MacDispatch = @Sendable () async -> PopopxAITaskResult?

    let history: @Sendable () throws -> [PopopxHealthBrief]
    let router: PopopxLocalAIRouter
    let now: @Sendable () -> Date
    let macDispatch: MacDispatch

    init(
        history: @escaping @Sendable () throws -> [PopopxHealthBrief] = {
            try PopopxHealthBriefCenter.shared.history()
        },
        router: PopopxLocalAIRouter = .shared,
        now: @escaping @Sendable () -> Date = { Date() },
        macDispatch: @escaping MacDispatch = { await PopopxHealthTrendAnalyzer.dispatchMacReport() }
    ) {
        self.history = history
        self.router = router
        self.now = now
        self.macDispatch = macDispatch
    }

    /// One paragraph for the card, or nil while fewer than two days exist.
    func analyze() async -> PopopxHealthTrend? {
        let briefs = (try? history()) ?? []
        guard let summary = Self.rulesSummary(briefs, language: PopopxHealthBriefLanguage.current()) else {
            return nil
        }
        let language = PopopxHealthBriefLanguage.current()
        let completion = PopopxLocalAICompletion(
            prompt: Self.polishPrompt(draft: summary.text, language: language),
            maxTokens: 220
        )
        if let answer = await router.complete(completion) {
            return PopopxHealthTrend(text: answer.text, source: .assistant, tier: answer.tier, days: summary.days)
        }
        return PopopxHealthTrend(text: summary.text, source: .rules, tier: nil, days: summary.days)
    }

    // MARK: Deterministic draft

    /// Averages over the newest 7 distinct days plus first→latest deltas. Two distinct days are
    /// the floor: one brief is a morning card, not a trend.
    static func rulesSummary(
        _ briefs: [PopopxHealthBrief],
        language: PopopxHealthBriefLanguage
    ) -> PopopxHealthTrendSummary? {
        var newestPerDay: [String: PopopxHealthBrief] = [:]
        for brief in briefs {
            if let existing = newestPerDay[brief.day] {
                if brief.createdAt > existing.createdAt { newestPerDay[brief.day] = brief }
            } else {
                newestPerDay[brief.day] = brief
            }
        }
        let ordered = newestPerDay.values.sorted { $0.day > $1.day }
        guard ordered.count >= 2 else { return nil }
        let window = Array(ordered.prefix(7))
        guard let latest = window.first, let earliest = window.last else { return nil }

        let steps = window.compactMap(\.steps)
        let hearts = window.compactMap(\.restingHeartRate)
        let sleeps = window.compactMap(\.sleepMinutes)
        guard !steps.isEmpty || !hearts.isEmpty || !sleeps.isEmpty else { return nil }

        let stepsAverage = steps.isEmpty ? nil : Int((Double(steps.reduce(0, +)) / Double(steps.count)).rounded())
        let heartAverage = hearts.isEmpty ? nil : Int((Double(hearts.reduce(0, +)) / Double(hearts.count)).rounded())
        let sleepAverage = sleeps.isEmpty ? nil : Int((Double(sleeps.reduce(0, +)) / Double(sleeps.count)).rounded())

        switch language {
        case .zh:
            var head = "最近 \(window.count) 天的本地简报（\(earliest.day) 至 \(latest.day)）："
            var facts: [String] = []
            if let stepsAverage { facts.append("平均步数 \(stepsAverage)") }
            if let heartAverage { facts.append("平均静息心率 \(heartAverage) bpm") }
            if let sleepAverage {
                facts.append("平均睡眠 \(PopopxHealthBriefComposer.sleepText(minutes: sleepAverage, language: .zh))")
            }
            head += facts.joined(separator: "，") + "。"
            var deltas: [String] = []
            if let a = earliest.steps, let b = latest.steps {
                deltas.append("步数" + deltaTextZh(b - a, unit: ""))
            }
            if let a = earliest.restingHeartRate, let b = latest.restingHeartRate {
                deltas.append("静息心率" + deltaTextZh(b - a, unit: " bpm"))
            }
            if let a = earliest.sleepMinutes, let b = latest.sleepMinutes {
                deltas.append("睡眠" + deltaTextZh(b - a, unit: " 分钟"))
            }
            let tail = deltas.isEmpty ? "" : "与最早一天相比，" + deltas.joined(separator: "，") + "。"
            return PopopxHealthTrendSummary(text: head + tail, days: window.count)
        case .en:
            var head = "Local briefs from the last \(window.count) days (\(earliest.day) to \(latest.day)): "
            var facts: [String] = []
            if let stepsAverage { facts.append("average steps \(stepsAverage)") }
            if let heartAverage { facts.append("average resting heart rate \(heartAverage) bpm") }
            if let sleepAverage {
                facts.append("average sleep \(PopopxHealthBriefComposer.sleepText(minutes: sleepAverage, language: .en))")
            }
            head += facts.joined(separator: ", ") + "."
            var deltas: [String] = []
            if let a = earliest.steps, let b = latest.steps {
                deltas.append("steps " + deltaTextEn(b - a, unit: ""))
            }
            if let a = earliest.restingHeartRate, let b = latest.restingHeartRate {
                deltas.append("resting heart rate " + deltaTextEn(b - a, unit: " bpm"))
            }
            if let a = earliest.sleepMinutes, let b = latest.sleepMinutes {
                deltas.append("sleep " + deltaTextEn(b - a, unit: " min"))
            }
            let tail = deltas.isEmpty ? "" : " Since the earliest day: " + deltas.joined(separator: ", ") + "."
            return PopopxHealthTrendSummary(text: head + tail, days: window.count)
        }
    }

    private static func deltaTextZh(_ delta: Int, unit: String) -> String {
        if delta > 0 { return "增加 \(delta)\(unit)" }
        if delta < 0 { return "减少 \(-delta)\(unit)" }
        return "持平"
    }

    private static func deltaTextEn(_ delta: Int, unit: String) -> String {
        if delta > 0 { return "up \(delta)\(unit)" }
        if delta < 0 { return "down \(-delta)\(unit)" }
        return "unchanged"
    }

    // MARK: Polish prompt

    static func polishPrompt(draft: String, language: PopopxHealthBriefLanguage) -> String {
        let replyLanguage = language == .zh ? "Simplified Chinese" : "English"
        return """
        Rewrite this weekly local health trend into one short paragraph. Keep every number \
        exactly as given, make no medical diagnosis, stay under 90 words, and reply in \
        \(replyLanguage).

        Trend:
        \(draft)
        """
    }

    // MARK: Mac rung

    /// The deep weekly report is the Mac Node's job: the phone sends the `healthSentinel`
    /// "report" command over the bonded node lane and the Mac answers later, in the chat.
    @MainActor
    static func dispatchMacReport() async -> PopopxAITaskResult? {
        let manager = DiscoverSubscriptionManager.shared
        guard let contactId = manager.nodeContactId else { return nil }
        guard manager.subscriptions.contains(where: { $0.serviceId == .healthSentinel }) else { return nil }
        let request = PopopxAIRuntime.Request(
            lane: .macNode(
                contactId: contactId,
                command: PopopxNodeCmd(serviceId: .healthSentinel, action: "report")
            ),
            deadline: .seconds(10)
        )
        for await event in await PopopxAIRuntime.shared.submit(request) {
            switch event.status {
            case .delivered, .queued, .failed, .expired:
                return PopopxAITaskResult(status: event.status, note: event.note, tier: .macNode)
            default:
                continue
            }
        }
        return nil
    }

    /// Whether the "Analyze on my Mac node" control should be offered at all.
    @MainActor
    static var macReportAvailable: Bool {
        let manager = DiscoverSubscriptionManager.shared
        return manager.nodeContactId != nil
            && manager.subscriptions.contains(where: { $0.serviceId == .healthSentinel })
    }
}
