//
//  PopopxHealthBriefCore.swift
//  POPOPX (iOS)
//
//  Zero-HealthKit morning briefs. The app never links HealthKit and never asks for health
//  permissions: the user's own Shortcuts automation reads Apple Watch samples and hands the
//  numbers over — through the `Log Local Health Briefing` App Intent or a
//  `popopx://health-brief?...` link — and this file turns them into a sealed, on-device brief.
//
//  Everything below is deliberately cloud-free: validation, the rules composer, storage
//  (AES-256-GCM via `PopopxPersonalMemoryStore`, which sits under Panic Wipe) and the link
//  router all run locally. The AI refinement step rides `PopopxAIRuntime` and degrades to the
//  rules text whenever the on-device assistant is unavailable.
//

import Foundation

// MARK: - Input and validation

/// What the Shortcut (or a test link) hands over. Every field is optional because a Shortcut
/// may only be able to read some of them; the values are raw and are filtered in `normalized`.
struct PopopxHealthBriefInput: Equatable, Codable, Sendable {
    var steps: Int?
    var restingHeartRate: Int?
    var sleepMinutes: Int?
    var dateString: String?

    init(steps: Int? = nil, restingHeartRate: Int? = nil, sleepMinutes: Int? = nil, dateString: String? = nil) {
        self.steps = steps
        self.restingHeartRate = restingHeartRate
        self.sleepMinutes = sleepMinutes
        self.dateString = dateString
    }

    /// Deliberately generous human limits. A Shortcut can pass anything; values outside these
    /// ranges are dropped instead of failing the whole import, so one broken reading never
    /// costs the user the rest of the brief.
    static let stepsRange = 0...200_000
    static let heartRateRange = 20...220
    static let sleepMinutesRange = 0...1_440

    enum DeepLinkKey: String, CaseIterable {
        case steps
        case restingHeartRate
        case sleepMinutes
        case dateString
    }

    /// `popopx://health-brief?steps=…&restingHeartRate=…&sleepMinutes=…[&dateString=…]`
    ///
    /// Strict on syntax, lenient on ranges: unknown keys, duplicate keys, fragments, a non-empty
    /// path and unparseable numbers all reject the whole link (a typo must not silently import a
    /// half-filled brief), while out-of-range numbers are filtered by `normalized` like any other
    /// input. A link carrying no metric at all is rejected here — there would be nothing to brief.
    init?(deepLink url: URL) {
        guard url.scheme?.lowercased() == "popopx",
              url.host?.lowercased() == "health-brief",
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              components.fragment == nil,
              components.path.isEmpty
        else { return nil }

        var steps: Int?
        var heartRate: Int?
        var sleepMinutes: Int?
        var dateString: String?
        var seen = Set<String>()

        for item in components.queryItems ?? [] {
            guard PopopxHealthBriefInput.DeepLinkKey(rawValue: item.name) != nil,
                  seen.insert(item.name).inserted,
                  let value = item.value, !value.isEmpty
            else { return nil }
            switch PopopxHealthBriefInput.DeepLinkKey(rawValue: item.name) {
            case .steps:
                guard let number = Int(value) else { return nil }
                steps = number
            case .restingHeartRate:
                guard let number = Int(value) else { return nil }
                heartRate = number
            case .sleepMinutes:
                guard let number = Int(value) else { return nil }
                sleepMinutes = number
            case .dateString:
                dateString = value
            case nil:
                return nil
            }
        }

        guard steps != nil || heartRate != nil || sleepMinutes != nil else { return nil }
        self.init(steps: steps, restingHeartRate: heartRate, sleepMinutes: sleepMinutes, dateString: dateString)
    }

    /// The filtered, storable shape. Drops out-of-range readings one field at a time; throws only
    /// when nothing usable remains. The day is either the caller's `dateString` (normalized to
    /// `yyyy-MM-dd`, UTC) or today; an unparseable date string also falls back to today rather
    /// than costing the user the metrics.
    func normalized(now: Date) throws -> PopopxHealthBriefMetrics {
        let filteredSteps = steps.flatMap { Self.stepsRange.contains($0) ? $0 : nil }
        let filteredHeartRate = restingHeartRate.flatMap { Self.heartRateRange.contains($0) ? $0 : nil }
        let filteredSleep = sleepMinutes.flatMap { Self.sleepMinutesRange.contains($0) ? $0 : nil }
        guard filteredSteps != nil || filteredHeartRate != nil || filteredSleep != nil else {
            throw PopopxHealthBriefError.noUsableValues
        }
        return PopopxHealthBriefMetrics(
            day: Self.parseDay(dateString) ?? Self.dayString(from: now),
            steps: filteredSteps,
            restingHeartRate: filteredHeartRate,
            sleepMinutes: filteredSleep
        )
    }

    // MARK: Day strings

    private static let dayOnlyFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "UTC")
        formatter.dateFormat = "yyyy-MM-dd"
        return formatter
    }()

    private static let isoFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.timeZone = TimeZone(identifier: "UTC")
        return formatter
    }()

    private static let isoFractionalFormatter: ISO8601DateFormatter = {
        let formatter = ISO8601DateFormatter()
        formatter.timeZone = TimeZone(identifier: "UTC")
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter
    }()

    /// The brief's logical day, `yyyy-MM-dd` in UTC. Accepts a bare date or a full ISO-8601
    /// timestamp; anything else yields nil (the caller falls back to today).
    static func parseDay(_ string: String?) -> String? {
        guard let trimmed = string?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return nil
        }
        if let date = dayOnlyFormatter.date(from: trimmed) {
            return dayOnlyFormatter.string(from: date)
        }
        if let date = isoFormatter.date(from: trimmed) ?? isoFractionalFormatter.date(from: trimmed) {
            return dayOnlyFormatter.string(from: date)
        }
        return nil
    }

    static func dayString(from date: Date) -> String {
        dayOnlyFormatter.string(from: date)
    }
}

/// The filtered shape a brief is composed from.
struct PopopxHealthBriefMetrics: Equatable, Sendable {
    let day: String
    let steps: Int?
    let restingHeartRate: Int?
    let sleepMinutes: Int?
}

enum PopopxHealthBriefError: Error, Equatable {
    /// Every metric was missing or out of range — there is no brief to compose.
    case noUsableValues
    /// Encoding the sealed payload failed; only possible if it is not valid UTF-8, i.e. a bug.
    case encodeFailed
}

// MARK: - Language

enum PopopxHealthBriefLanguage: String, Sendable {
    case zh
    case en

    /// The app's active localization decides the brief's language, so a Chinese user gets
    /// Chinese dialogs from Siri and from the intent.
    static func current(bundle: Bundle = .main) -> PopopxHealthBriefLanguage {
        let preferred = bundle.preferredLocalizations.first ?? Locale.preferredLanguages.first ?? "en"
        return preferred.hasPrefix("zh") ? .zh : .en
    }
}

// MARK: - Rules composer

/// Deterministic morning-card copy. This is the brief's floor: it always produces a complete,
/// factual text from the metrics alone, which is what the intent dialog, the Discover page and
/// the AI refinement all start from.
///
/// Copy comes from `Localizable.strings` through the passed bundle (English text is the key), so
/// the brief speaks every shipped language, not just the two the stored `language` field knows.
enum PopopxHealthBriefComposer {
    struct Composed: Equatable, Sendable {
        let text: String
        let dialog: String
    }

    static func compose(_ metrics: PopopxHealthBriefMetrics, bundle: Bundle = .main) -> Composed {
        var lines = [localized("Good morning. Here is today's local health brief.", bundle: bundle)]
        if let steps = metrics.steps {
            let verdict: String
            switch steps {
            case 10_000...: verdict = localized("your activity target is met", bundle: bundle)
            case 6_000...: verdict = localized("close to your usual activity", bundle: bundle)
            default: verdict = localized("a quieter day than usual", bundle: bundle)
            }
            lines.append(String(format: localized("Steps: %d — %@.", bundle: bundle), steps, verdict))
        }
        if let heartRate = metrics.restingHeartRate {
            let verdict: String
            switch heartRate {
            case ...60: verdict = localized("recovery looks good", bundle: bundle)
            case ...75: verdict = localized("within the normal range", bundle: bundle)
            default: verdict = localized("a little high — take it easy today", bundle: bundle)
            }
            lines.append(String(format: localized("Resting heart rate: %d bpm — %@.", bundle: bundle), heartRate, verdict))
        }
        if let sleep = metrics.sleepMinutes {
            let verdict: String
            switch sleep {
            case 420...: verdict = localized("plenty of rest", bundle: bundle)
            case 360...: verdict = localized("slightly short", bundle: bundle)
            default: verdict = localized("clearly short", bundle: bundle)
            }
            lines.append(
                String(
                    format: localized("Sleep: %@ — %@.", bundle: bundle),
                    sleepText(minutes: sleep, bundle: bundle),
                    verdict
                )
            )
        }
        lines.append(advice(metrics, bundle: bundle))
        return Composed(
            text: lines.joined(separator: "\n"),
            dialog: localized("Local health brief sealed on this phone.", bundle: bundle)
        )
    }

    static func sleepText(minutes: Int, bundle: Bundle = .main) -> String {
        let hours = minutes / 60
        let rest = minutes % 60
        if hours == 0 { return String(format: localized("%d min", bundle: bundle), rest) }
        if rest == 0 { return String(format: localized("%d h", bundle: bundle), hours) }
        return String(format: localized("%d h %d min", bundle: bundle), hours, rest)
    }

    private static func advice(_ metrics: PopopxHealthBriefMetrics, bundle: Bundle) -> String {
        if let sleep = metrics.sleepMinutes, sleep < 360 {
            return localized("Prioritise an early night, and a 20-minute nap if you can.", bundle: bundle)
        }
        if let heartRate = metrics.restingHeartRate, heartRate > 75 {
            return localized("Keep it low intensity, drink water, and watch recovery.", bundle: bundle)
        }
        if let steps = metrics.steps, steps >= 10_000 {
            return localized("Keep the rhythm — stretch for ten minutes tonight.", bundle: bundle)
        }
        if let steps = metrics.steps, steps < 6_000 {
            return localized("Fit in a 20-minute brisk walk.", bundle: bundle)
        }
        return localized("Hold the current pace — steady as it goes.", bundle: bundle)
    }

    static func localized(_ key: String, bundle: Bundle) -> String {
        bundle.localizedString(forKey: key, value: nil, table: nil)
    }
}

// MARK: - Record

/// One sealed brief, exactly as it lives inside the encrypted store.
struct PopopxHealthBrief: Codable, Equatable, Sendable, Identifiable {
    enum Source: String, Codable, Sendable {
        /// The deterministic composer alone.
        case rules
        /// The composer, refined by the on-device assistant.
        case assistant
    }

    let id: String
    let createdAt: Date
    let day: String
    let steps: Int?
    let restingHeartRate: Int?
    let sleepMinutes: Int?
    let text: String
    let dialog: String
    let source: Source
    let language: String
}

// MARK: - Template

/// The sample link the Discover page copies for the user and the "import once" button uses.
/// Kept next to the validator so the template can never drift out of the parser's dialect; a
/// test round-trips `link` through `PopopxHealthBriefInput(deepLink:)`.
enum PopopxHealthBriefTemplate {
    static let steps = 8_123
    static let restingHeartRate = 56
    static let sleepMinutes = 452

    static var input: PopopxHealthBriefInput {
        PopopxHealthBriefInput(
            steps: steps,
            restingHeartRate: restingHeartRate,
            sleepMinutes: sleepMinutes
        )
    }

    static var link: String {
        "popopx://health-brief?steps=\(steps)&restingHeartRate=\(restingHeartRate)&sleepMinutes=\(sleepMinutes)"
    }
}

// MARK: - Center

/// The feature's one entry point: validate → compose → (optionally refine) → seal.
///
/// Storage rides `PopopxPersonalMemoryStore`, so a brief is AES-256-GCM sealed under the
/// Keychain-held master key, one file per record, and inherits the store's Panic Wipe
/// conformance — deleting the app's data erases briefs with the same sweep as every other
/// memory on the shelf.
final class PopopxHealthBriefCenter: Sendable {
    static let shared = PopopxHealthBriefCenter()

    /// Briefs live on a dedicated project shelf; "erase all health records" removes exactly
    /// this scope and never touches personal memories.
    static let scope = PopopxMemoryScope.project("health.brief")

    /// Refines the draft text; nil keeps the rules text. `history` is the composer's own draft
    /// so an assistant can rewrite rather than invent.
    typealias Narrator = @Sendable (_ prompt: String, _ history: [String]) async -> String?

    let store: PopopxPersonalMemoryStore
    private let narrator: Narrator?
    private let now: @Sendable () -> Date

    init(
        store: PopopxPersonalMemoryStore = .shared,
        narrator: Narrator? = PopopxHealthBriefCenter.defaultNarrator,
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.store = store
        self.narrator = narrator
        self.now = now
    }

    /// Turns raw Shortcut values into a sealed brief. Throws `.noUsableValues` when every
    /// metric was missing or out of range, and surfaces storage failures (e.g. a still-locked
    /// Keychain item during a background automation) to the caller's dialog.
    func generate(_ raw: PopopxHealthBriefInput) async throws -> PopopxHealthBrief {
        let stamp = now()
        let metrics = try raw.normalized(now: stamp)
        let language = PopopxHealthBriefLanguage.current()
        let composed = PopopxHealthBriefComposer.compose(metrics)

        var text = composed.text
        var source = PopopxHealthBrief.Source.rules
        if let narrator {
            let prompt = Self.narrationPrompt(draft: composed.text, language: language)
            if let refined = await narrator(prompt, [composed.text]) {
                let trimmed = refined.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty {
                    text = trimmed
                    source = .assistant
                }
            }
        }

        let brief = PopopxHealthBrief(
            id: UUID().uuidString.lowercased(),
            createdAt: stamp,
            day: metrics.day,
            steps: metrics.steps,
            restingHeartRate: metrics.restingHeartRate,
            sleepMinutes: metrics.sleepMinutes,
            text: text,
            dialog: composed.dialog,
            source: source,
            language: language.rawValue
        )
        guard let json = String(data: try JSONEncoder().encode(brief), encoding: .utf8) else {
            throw PopopxHealthBriefError.encodeFailed
        }
        try store.remember(json, scope: Self.scope, now: stamp)
        return brief
    }

    /// Sealed briefs, newest first. A record that fails to decode (wrong key after a restore,
    /// say) is skipped rather than failing the whole page.
    func history(limit: Int = 30) throws -> [PopopxHealthBrief] {
        let decoder = JSONDecoder()
        return try store.recall(Self.scope, limit: limit).compactMap { text in
            guard let data = text.data(using: .utf8) else { return nil }
            return try? decoder.decode(PopopxHealthBrief.self, from: data)
        }
    }

    func latest() throws -> PopopxHealthBrief? {
        try history(limit: 1).first
    }

    /// The Discover page's "erase all health records": removes exactly the health shelf.
    @discardableResult
    func purge() throws -> Int {
        try store.forget(Self.scope)
    }

    // MARK: AI refinement

    /// The live narrator: one on-device assistant turn with a short deadline. When no session
    /// is attached (today's reality — see `PopopxAILiveExecutor`) the lane fails immediately
    /// and the rules text ships, which keeps the brief fully functional offline.
    static let defaultNarrator: Narrator = { prompt, history in
        let request = PopopxAIRuntime.Request(
            lane: .onDevice(prompt: prompt, history: history),
            deadline: .seconds(4)
        )
        for await event in await PopopxAIRuntime.shared.submit(request) {
            switch event.status {
            case .delivered:
                return event.note
            case .failed, .expired:
                return nil
            default:
                continue
            }
        }
        return nil
    }

    static func narrationPrompt(draft: String, language: PopopxHealthBriefLanguage) -> String {
        let replyLanguage = language == .zh ? "Simplified Chinese" : "English"
        return """
        Rewrite this local health brief into one short morning card. Keep every number exactly \
        as given, make no medical diagnosis, stay under 80 words, and reply in \(replyLanguage).

        Brief:
        \(draft)
        """
    }
}

// MARK: - Deep-link router

/// The `popopx://health-brief?...` funnel, registered next to the other deep links in
/// `ContentView`. A parseable link is consumed and generation runs off the main actor; a
/// malformed one falls through to the app's generic invalid-URL alert on purpose.
@MainActor
final class PopopxHealthBriefLinkRouter {
    static let shared = PopopxHealthBriefLinkRouter()

    private let center: PopopxHealthBriefCenter

    init(center: PopopxHealthBriefCenter = .shared) {
        self.center = center
    }

    /// Returns true when the URL belonged to this feature and was imported.
    @discardableResult
    func handleURLOpen(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "popopx", url.host?.lowercased() == "health-brief" else {
            return false
        }
        guard let input = PopopxHealthBriefInput(deepLink: url) else { return false }
        Task { _ = try? await center.generate(input) }
        return true
    }
}
