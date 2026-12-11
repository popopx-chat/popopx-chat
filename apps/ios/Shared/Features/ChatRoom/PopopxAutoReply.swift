//
//  PopopxAutoReply.swift
//  POPOPX (iOS)
//
//  The on-device auto-reply, in three tiers: draft-only by default, whitelist auto-send on top,
//  and a hard downgrade back to draft whenever a reply would be risky, quiet hours are on, or the
//  per-conversation loop breaker has tripped. Every sentence is composed by the local inference
//  ladder, which never touches the network; the coordinator never reads the calendar or files.
//

import SwiftUI

// MARK: - Settings

/// One persisted settings blob. The whole value round-trips as JSON under a single key so a
/// partially written page can never leave two fields disagreeing between launches. `Sendable`
/// because generation hands the snapshot to a detached utility task.
struct PopopxAutoReplySettings: Codable, Equatable, Sendable {
    enum Mode: String, Codable, CaseIterable {
        case off
        case draft
    }

    /// The per-chat override. `.off` silences one conversation; `.draft` forces the safe tier even
    /// when the contact is whitelisted. There is deliberately no `.autoSend` case: auto-send only
    /// ever comes from the whitelist, so a per-chat switch cannot smuggle a contact past it.
    enum ChatOverride: String, Codable, CaseIterable {
        case off
        case draft
    }

    enum Role: String, Codable, CaseIterable {
        case professional
        case friend
        case support
    }

    var mode: Mode = .draft
    var whitelist: [Int64] = []
    var overrides: [String: ChatOverride] = [:]
    var role: Role = .professional
    var customPrompt: String = ""
    var norms: [String] = PopopxAutoReplySettings.defaultNorms
    var quietEnabled: Bool = true
    var quietStartMinute: Int = 22 * 60
    var quietEndMinute: Int = 8 * 60
    var markerEnabled: Bool = true

    private enum CodingKeys: String, CodingKey {
        case mode, whitelist, overrides, role, customPrompt, norms
        case quietEnabled, quietStartMinute, quietEndMinute, markerEnabled
    }

    init() {}

    /// Field-by-field fallback so a blob written by an older build keeps answering instead of
    /// resetting the page; a key that is missing takes its default, not a decode failure.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        mode = try c.decodeIfPresent(Mode.self, forKey: .mode) ?? .draft
        whitelist = try c.decodeIfPresent([Int64].self, forKey: .whitelist) ?? []
        overrides = try c.decodeIfPresent([String: ChatOverride].self, forKey: .overrides) ?? [:]
        role = try c.decodeIfPresent(Role.self, forKey: .role) ?? .professional
        customPrompt = try c.decodeIfPresent(String.self, forKey: .customPrompt) ?? ""
        norms = try c.decodeIfPresent([String].self, forKey: .norms) ?? Self.defaultNorms
        quietEnabled = try c.decodeIfPresent(Bool.self, forKey: .quietEnabled) ?? true
        quietStartMinute = try c.decodeIfPresent(Int.self, forKey: .quietStartMinute) ?? 22 * 60
        quietEndMinute = try c.decodeIfPresent(Int.self, forKey: .quietEndMinute) ?? 8 * 60
        markerEnabled = try c.decodeIfPresent(Bool.self, forKey: .markerEnabled) ?? true
    }

    func isWhitelisted(_ contactId: Int64) -> Bool { whitelist.contains(contactId) }

    func override(for contactId: Int64) -> ChatOverride? { overrides[String(contactId)] }

    mutating func setOverride(_ value: ChatOverride?, for contactId: Int64) {
        if let value {
            overrides[String(contactId)] = value
        } else {
            overrides[String(contactId)] = nil
        }
    }

    mutating func setWhitelisted(_ on: Bool, contactId: Int64) {
        if on {
            if !whitelist.contains(contactId) { whitelist.append(contactId) }
        } else {
            whitelist.removeAll { $0 == contactId }
        }
    }

    /// Editable norms, one line each. The defaults are localized at first launch; once the blob
    /// exists the user's own list is what ships.
    static var defaultNorms: [String] {
        [
            NSLocalizedString("Keep replies short — at most three sentences.", comment: "auto-reply default norm"),
            NSLocalizedString("Never promise payments, prices or any transfer of money.", comment: "auto-reply default norm"),
            NSLocalizedString("Never share verification codes, passwords, addresses or the owner's calendar.", comment: "auto-reply default norm"),
            NSLocalizedString("Answer only what was asked; never invent facts about the owner.", comment: "auto-reply default norm"),
            NSLocalizedString("If the message needs the owner's decision, say they will reply personally.", comment: "auto-reply default norm")
        ]
    }
}

// MARK: - Store

@MainActor
final class PopopxAutoReplyStore: ObservableObject {
    static let shared = PopopxAutoReplyStore()

    static let settingsKey = "popopx.autoreply.settings.v1"

    /// Bindable by the settings page; every write immediately re-serialises the whole blob.
    @Published var settings: PopopxAutoReplySettings {
        didSet { Self.save(settings, to: defaults) }
    }

    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        settings = Self.load(from: defaults)
    }

    static func load(from defaults: UserDefaults) -> PopopxAutoReplySettings {
        guard let data = defaults.data(forKey: settingsKey),
              let decoded = try? JSONDecoder().decode(PopopxAutoReplySettings.self, from: data)
        else { return PopopxAutoReplySettings() }
        return decoded
    }

    static func save(_ settings: PopopxAutoReplySettings, to defaults: UserDefaults) {
        guard let data = try? JSONEncoder().encode(settings) else { return }
        defaults.set(data, forKey: settingsKey)
    }
}

// MARK: - Risk

/// The high-risk ladder. A tripped category turns a would-be auto-send into a draft; it never
/// blocks the draft itself, because answering by hand is exactly what the downgrade is for.
enum PopopxAutoReplyRisk {
    enum Category: String, Equatable {
        case credentials
        case money
        case privateSchedule
    }

    struct Hit: Equatable {
        let category: Category
        let term: String
    }

    private static let credentials = [
        "验证码", "密码", "口令", "动态码", "校验码", "短信码", "登录码", "身份证", "验证身份",
        "verification code", "password", "passcode", "otp", "2fa", "one-time code",
        "security code", "cvv", "pin code", "login code", "social security"
    ]
    private static let money = [
        "转账", "汇款", "付款", "支付", "打钱", "借钱", "还钱", "红包", "银行卡", "卡号",
        "账号", "金额", "收款", "手续费", "付款码", "转我", "借我", "给我转",
        "transfer", "payment", "pay me", "paypal", "wire transfer", "bank account",
        "card number", "invoice", "refund", "deposit", "crypto", "bitcoin", "usdt",
        "iban", "western union", "gift card"
    ]
    private static let privateSchedule = [
        "日程", "日历", "行程", "安排", "会议", "日程表", "几点有空", "有空吗", "在家",
        "住址", "家庭地址", "地址", "行踪", "出差",
        "schedule", "calendar", "availability", "appointment", "meeting",
        "are you home", "home address", "where are you", "your address", "free time", "free tomorrow"
    ]

    static func classify(_ text: String) -> Hit? {
        let lowered = text.lowercased()
        for (category, terms) in [(Category.credentials, credentials), (.money, money), (.privateSchedule, privateSchedule)] {
            for term in terms where contains(term, in: lowered) {
                return Hit(category: category, term: term)
            }
        }
        return nil
    }

    /// CJK terms match as substrings; Latin terms need word boundaries so `otp` does not fire
    /// inside `prototype` and `pin code` does not fire inside `shipping code`.
    private static func contains(_ term: String, in lowered: String) -> Bool {
        let isLatin = term.unicodeScalars.allSatisfy { $0.isASCII }
        if isLatin {
            let pattern = "\\b" + NSRegularExpression.escapedPattern(for: term) + "\\b"
            return lowered.range(of: pattern, options: .regularExpression) != nil
        }
        return lowered.contains(term)
    }
}

// MARK: - Loop ledger

/// Per-conversation auto-send timestamps. Persisted so a relaunch cannot hand a looping peer a
/// fresh allowance; pruned to the decision window on every read and capped at ten rows.
enum PopopxAutoReplyLoopLedger {
    static let window: TimeInterval = 30 * 60
    static let limit = 3

    static func key(_ contactId: Int64) -> String { "popopx.autoreply.loop.\(contactId)" }

    static func recentSends(contactId: Int64, now: Date, defaults: UserDefaults = .standard) -> [Date] {
        let raw = defaults.array(forKey: key(contactId)) as? [Double] ?? []
        return raw
            .map(Date.init(timeIntervalSince1970:))
            .filter { now.timeIntervalSince($0) < window && $0.timeIntervalSince(now) < 60 }
    }

    static func noteSend(contactId: Int64, at date: Date, defaults: UserDefaults = .standard) {
        var recent = recentSends(contactId: contactId, now: date, defaults: defaults)
        recent.append(date)
        defaults.set(recent.suffix(10).map(\.timeIntervalSince1970), forKey: key(contactId))
    }
}

// MARK: - Policy

enum PopopxAutoReplyDraftTrigger: Equatable {
    case globalDefault
    case forcedPerChat
    case risky(PopopxAutoReplyRisk.Category)
    case quietHours
    case loopBreaker
    case sendFailed
}

enum PopopxAutoReplyDecision: Equatable {
    case silent
    case draft(PopopxAutoReplyDraftTrigger)
    case autoSend
}

/// The whole decision table, pure and total so every branch is unit-testable without a model,
/// a network, or a real clock.
enum PopopxAutoReplyPolicy {
    struct Evaluation {
        var settings: PopopxAutoReplySettings
        var contactId: Int64
        var text: String
        var now: Date
        var minuteOfDay: Int
        var recentAutoSends: [Date]
        var membershipAllowed: Bool
    }

    static func decide(_ e: Evaluation) -> PopopxAutoReplyDecision {
        guard e.membershipAllowed else { return .silent }
        guard e.settings.mode != .off else { return .silent }
        let text = e.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !PopopxAutoReplyComposer.carriesMarker(text) else { return .silent }

        let override = e.settings.override(for: e.contactId)
        if override == .off { return .silent }

        if e.settings.isWhitelisted(e.contactId), override != .draft {
            if let hit = PopopxAutoReplyRisk.classify(text) { return .draft(.risky(hit.category)) }
            if e.settings.quietEnabled,
               isQuiet(e.minuteOfDay, start: e.settings.quietStartMinute, end: e.settings.quietEndMinute) {
                return .draft(.quietHours)
            }
            if recentCount(e.recentAutoSends, now: e.now) >= PopopxAutoReplyLoopLedger.limit {
                return .draft(.loopBreaker)
            }
            return .autoSend
        }
        if override == .draft { return .draft(.forcedPerChat) }
        return .draft(.globalDefault)
    }

    /// Wrap-around aware: 22:00 → 08:00 covers the night, and an equal pair counts as no window
    /// rather than as a whole-day mute.
    static func isQuiet(_ minuteOfDay: Int, start: Int, end: Int) -> Bool {
        if start == end { return false }
        if start < end { return minuteOfDay >= start && minuteOfDay < end }
        return minuteOfDay >= start || minuteOfDay < end
    }

    static func recentCount(_ sends: [Date], now: Date) -> Int {
        sends.filter { now.timeIntervalSince($0) >= 0 && now.timeIntervalSince($0) < PopopxAutoReplyLoopLedger.window }.count
    }
}

// MARK: - Composer

enum PopopxAutoReplyComposer {
    /// The marker is a wire literal, never localized: both devices match it verbatim, and
    /// `carriesMarker` is what stops two assistants from answering each other forever.
    static let markerTag = "[本机助理·自动应答]"
    static let marker = "\n\n" + markerTag

    /// Speaker tags repeated verbatim in the instructions, the history and the final anchor so
    /// the model can match them. Qwen3 1.7B reads a bare "New message: …" as material to draft
    /// from: the contact's 「在茶馆喝茶，要不要一起来喝茶」 came back as the OWNER inviting the
    /// contact to tea (field report 2026-12-10).
    static let ownerTag = "我（机主）："
    static let contactTag = "对方（联系人）："
    static let ownerAnchorTag = "我（机主）的回复："

    /// A completion sometimes restarts with the anchor it was cued with; that is formatting
    /// noise, not content — strip exactly one leading owner tag (the compact Pocket template
    /// ends on the short anchors `我：`/`me:`).
    static func stripLeadingAnchor(_ text: String) -> String {
        var body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        for tag in [ownerAnchorTag, ownerTag, "我：", "me:"] where body.hasPrefix(tag) {
            body = String(body.dropFirst(tag.count)).trimmingCharacters(in: .whitespacesAndNewlines)
            break
        }
        return body
    }

    static func carriesMarker(_ text: String) -> Bool { text.contains(markerTag) }

    static func outgoing(_ body: String, settings: PopopxAutoReplySettings) -> String {
        settings.markerEnabled ? body + marker : body
    }

    static func roleLine(_ role: PopopxAutoReplySettings.Role) -> String {
        switch role {
        case .professional: "Write as a professional assistant: precise, courteous, no small talk."
        case .friend: "Write in a warm, casual tone, like a close friend of the owner."
        case .support: "Write as a patient, solution-oriented on-duty support agent."
        }
    }

    /// One prompt string on purpose: the MNN C API applies its chat template to a single user
    /// turn, so a separate system slot would be honored by one engine and dropped by another.
    /// The prompt ends on the owner's reply anchor, so a completion continues AS the owner.
    ///
    /// The system clock as one prompt line. Field report 2026-12-10: at 17:39 the model called
    /// 「明天喝茶」 "today 3 pm" — a past moment — and invented a tea house nobody named; the
    /// model cannot know the wall clock unless the prompt carries it.
    static func timeContextLine(now: Date = Date(), calendar: Calendar = .current) -> String {
        let c = calendar.dateComponents([.year, .month, .day, .hour, .minute, .weekday], from: now)
        let weekdays = ["日", "一", "二", "三", "四", "五", "六"]
        let weekday = weekdays[max(1, min(7, c.weekday ?? 1)) - 1]
        let hour = c.hour ?? 0
        let period = hour < 6 ? "凌晨" : hour < 12 ? "上午" : hour < 13 ? "中午" : hour < 18 ? "下午" : "晚上"
        return String(
            format: "当前本机时间：%04d-%02d-%02d（周%@）%02d:%02d（%@）",
            c.year ?? 0, c.month ?? 0, c.day ?? 0, weekday, hour, c.minute ?? 0, period
        )
    }

    /// `scheduleContext` is the calendar helper's one-line busy summary — times only, nil unless
    /// the user enabled the helper and the OS grant exists. It swaps the blanket "never mention
    /// the calendar" rule for a narrower one: the hours may guide the reply, but nothing about
    /// the calendar may be spoken aloud.
    ///
    /// `personaInstruction` is the current conversation's reply persona — one sanitized line,
    /// resolved per contact by `PopopxReplyPersonaStore` and placed directly below the identity
    /// anchor, so tone and boundaries bind before any other rule can be read.
    ///
    /// `now` is injected so tests can pin the clock; production callers pass the coordinator's
    /// clock. The line plus the two rules below are what keep the model out of past moments and
    /// invented venues.
    static func prompt(
        incoming: String,
        history: [PopopxAutoReplyHistoryLine],
        settings: PopopxAutoReplySettings,
        scheduleContext: String? = nil,
        personaInstruction: String? = nil,
        now: Date = Date()
    ) -> String {
        let language = incoming.unicodeScalars.contains { (0x4E00...0x9FFF).contains($0.value) } ? "Simplified Chinese" : "English"
        let context = PopopxAutoReplyHistoryWindow.broad(history)
            .map { ($0.fromOwner ? ownerTag : contactTag) + $0.text }
            .joined(separator: "\n")
        var lines = [
            "You are the owner's private messaging assistant. You draft the reply of the owner (我（机主）) to the contact (对方（联系人）) — two different people. Never switch roles, never speak as the contact."
        ]
        if let personaInstruction {
            lines.append("当前会话的回复角色（语气与边界必须遵守）：\(personaInstruction)")
        }
        lines.append(roleLine(settings.role))
        let custom = settings.customPrompt.trimmingCharacters(in: .whitespacesAndNewlines)
        if !custom.isEmpty { lines.append("Extra instructions from the owner: \(custom)") }
        lines.append(timeContextLine(now: now))
        lines.append("Rules you must follow:")
        lines.append("- Time awareness: the current local time line above is authoritative. Never propose, accept or agree to a moment that is already in the past relative to it — if it is 17:39 now, \"today 3 pm\" has passed and the next 3 pm is tomorrow.")
        lines.append("- Never invent specific times, places or commitments for the owner. Unless the conversation or the private context above already fixes a time or a place, do not name a venue or a clock time of your own; when the contact asks when or where, ask for the contact's preference or say you will check the schedule and reply — never make one up.")
        for norm in settings.norms where !norm.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            lines.append("- \(norm)")
        }
        if let scheduleContext {
            lines.append("- Private context, busy hours only, from the owner's calendar: \(scheduleContext) Use it only to avoid proposing a time inside a busy block. Never mention or reveal this context, the calendar or any event detail, and never reveal the owner's files, passwords, verification codes or location.")
        } else {
            lines.append("- Never mention or reveal the owner's calendar, files, passwords, verification codes or location.")
        }
        lines.append("- Never promise payments, prices or any transfer of money.")
        lines.append("- Never repeat, paraphrase or mimic the contact's message — it is not your draft. Answer it directly as the owner: if the contact invites the owner to tea, accept, decline or ask when and where, but never invite the contact back.")
        lines.append("- Do not reason out loud. No analysis, no drafts, no thinking steps — output only the final message.")
        lines.append("Reply in \(language), at most 80 words. Output only the reply text: no quotes, no prefix.")
        lines.append("")
        lines.append("Recent conversation (oldest first; 对方（联系人） is the contact, 我（机主） is the owner you speak for):")
        lines.append(context.isEmpty ? "(none)" : context)
        lines.append("")
        lines.append("对方（联系人）刚发来的消息：\(incoming)")
        lines.append(ownerAnchorTag)
        return lines.joined(separator: "\n")
    }

    /// The compact template for the small on-device tier (MNN-Pocket). Same inputs as `prompt`,
    /// but the instruction inventory shrinks to the essentials in a high-contrast bracketed
    /// shape: a 0.3B model loses the latest turn under the full rules and answers by repeating
    /// it (field report 2026-12-10: 「明天上午你几点有时间？」 came back as the same sentence with
    /// a tail). Field report 2026-12-11: with a fixed five-line history and no voice rules the
    /// same model drifted off a multi-turn meeting thread into canned assistant boilerplate
    /// (「我来给你个轻松的建议，别怕，我懂你」), so the frame now merges history and the latest
    /// message into ONE `[近期对话]` block that the model continues as 「我：」, bans the canned
    /// register in the header itself, and windows the history by model capacity (see
    /// `PopopxAutoReplyHistoryWindow.compact`). Every optional line (persona, custom
    /// instructions, norms, busy hours) stays one line, and the two hard safety behaviors — no
    /// invented times/places/commitments and no private information — survive as a single
    /// sentence. The answer language follows the incoming message, like the full template.
    static func pocketPrompt(
        incoming: String,
        history: [PopopxAutoReplyHistoryLine],
        settings: PopopxAutoReplySettings,
        scheduleContext: String? = nil,
        personaInstruction: String? = nil,
        now: Date = Date()
    ) -> String {
        let chinese = incoming.unicodeScalars.contains { (0x4E00...0x9FFF).contains($0.value) }
        let window = PopopxAutoReplyHistoryWindow.compact(history, now: now)
        var conversation = window.map { line in
            let tag = chinese ? (line.fromOwner ? "我：" : "对方：") : (line.fromOwner ? "me: " : "them: ")
            return tag + line.text
        }
        // The incoming message usually already sits in the history (the handle fires after the
        // item lands); the frame appends it as the closing turn, so a trailing duplicate is
        // removed rather than shown twice.
        if let last = window.last, !last.fromOwner,
           last.text.trimmingCharacters(in: .whitespacesAndNewlines)
               == incoming.trimmingCharacters(in: .whitespacesAndNewlines) {
            conversation.removeLast()
        }
        conversation.append((chinese ? "对方：" : "them: ") + incoming)
        var lines: [String] = []
        if chinese {
            lines.append("你是「我」，用「\(compactRoleName(settings.role))」的真实自然口吻回复「对方」。结合近期对话直接回答，严禁重复或改写对方的话，严禁说「我来给你建议/别怕/我懂你」等套话，只输出1句简短自然的人话。")
            lines.append("不要编造具体时间、地点或承诺；不要透露任何隐私信息。")
            if let personaInstruction { lines.append("口吻要求：\(personaInstruction)") }
            let custom = settings.customPrompt.trimmingCharacters(in: .whitespacesAndNewlines)
            if !custom.isEmpty { lines.append("补充要求：\(custom)") }
            for norm in settings.norms where !norm.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                lines.append("- \(norm)")
            }
            if let scheduleContext {
                lines.append("忙闲时段（仅用于避开忙碌时间，绝不要提及）：\(scheduleContext)")
            }
            lines.append(compactTimeLine(now: now, chinese: true))
            lines.append("[近期对话]")
            lines.append(contentsOf: conversation)
            lines.append("我：")
        } else {
            lines.append("You are \"me\", replying to \"them\" as \(compactRoleName(settings.role, chinese: false)) in a real, natural voice. Use the recent conversation to answer directly. Never repeat or rewrite their words, and never use canned phrases like \"let me give you a suggestion / don't be afraid / I understand you\" — output one short natural sentence only.")
            lines.append("Do not invent specific times, places or commitments; never reveal private information.")
            if let personaInstruction { lines.append("Tone: \(personaInstruction)") }
            let custom = settings.customPrompt.trimmingCharacters(in: .whitespacesAndNewlines)
            if !custom.isEmpty { lines.append("Extra instructions: \(custom)") }
            for norm in settings.norms where !norm.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                lines.append("- \(norm)")
            }
            if let scheduleContext {
                lines.append("Busy hours (only to avoid busy times; never mention): \(scheduleContext)")
            }
            lines.append(compactTimeLine(now: now, chinese: false))
            lines.append("[Recent conversation]")
            lines.append(contentsOf: conversation)
            lines.append("me:")
        }
        return lines.joined(separator: "\n")
    }

    /// The compact template's clock line — `当前时间：2026-12-11 周五 14:05` — short enough for a
    /// 0.3B prompt budget but still absolute: the weekday is what a model needs to keep 「明天」
    /// straight.
    static func compactTimeLine(now: Date = Date(), calendar: Calendar = .current, chinese: Bool = true) -> String {
        let c = calendar.dateComponents([.year, .month, .day, .hour, .minute, .weekday], from: now)
        let weekdays = chinese
            ? ["日", "一", "二", "三", "四", "五", "六"]
            : ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"]
        let weekday = weekdays[max(1, min(7, c.weekday ?? 1)) - 1]
        return String(
            format: chinese ? "当前时间：%04d-%02d-%02d 周%@ %02d:%02d" : "Current time: %04d-%02d-%02d %@ %02d:%02d",
            c.year ?? 0, c.month ?? 0, c.day ?? 0, weekday, c.hour ?? 0, c.minute ?? 0
        )
    }

    private static func compactRoleName(_ role: PopopxAutoReplySettings.Role, chinese: Bool = true) -> String {
        switch role {
        case .professional: chinese ? "专业助理" : "a professional assistant"
        case .friend: chinese ? "亲密朋友" : "a close friend"
        case .support: chinese ? "客服人员" : "a support agent"
        }
    }

    /// The generation rung. It goes through the local router, whose text path is Apple's
    /// on-device model and the bundled MNN engine only — the Mac node is a dispatch target and
    /// is never asked for a sentence, so auto-reply content cannot leave this phone.
    static func generate(
        incoming: String,
        history: [PopopxAutoReplyHistoryLine],
        settings: PopopxAutoReplySettings,
        scheduleContext: String? = nil,
        personaInstruction: String? = nil,
        now: Date = Date()
    ) async -> String? {
        let prompt = prompt(
            incoming: incoming,
            history: history,
            settings: settings,
            scheduleContext: scheduleContext,
            personaInstruction: personaInstruction,
            now: now
        )
        let compactPrompt = pocketPrompt(
            incoming: incoming,
            history: history,
            settings: settings,
            scheduleContext: scheduleContext,
            personaInstruction: personaInstruction,
            now: now
        )
        let completion = PopopxLocalAICompletion(prompt: prompt, compactPrompt: compactPrompt, maxTokens: 220)
        return await guardedDraft(incoming: incoming) { isRetry in
            let shaped = isRetry ? retryCompletion(completion, incoming: incoming) : completion
            return await PopopxLocalAIRouter.shared.complete(shaped)?.text
        }
    }

    /// The voice-enforcement walk, split from `generate` so a test can script the attempts: a
    /// clean draft is returned as is; a draft that parrots the contact OR leans on canned
    /// assistant boilerplate buys exactly one fast retry — the second attempt is told it is a
    /// retry and carries the corrective hint (see `retryCompletion`); a second violation falls
    /// back to the deterministic acknowledgement. `nil` from the engine means "no local model
    /// answered" and stays `nil` — a retry cannot conjure an engine.
    static func guardedDraft(
        incoming: String,
        attempt: (_ isRetry: Bool) async -> String?
    ) async -> String? {
        for isRetry in [false, true] {
            guard let text = await attempt(isRetry) else { return nil }
            let body = stripLeadingAnchor(text)
            guard !body.isEmpty else { return nil }
            if !PopopxParrotGuard.intercepts(body, echoing: incoming),
               !PopopxNaturalVoiceGuard.intercepts(body) { return body }
        }
        return PopopxParrotGuard.fallbackReply(incoming: incoming)
    }

    /// The reshaped request for the one retry: the corrective hint precedes both prompt variants
    /// because the seam cannot know which resident model answers; a compact-less completion
    /// stays compact-less.
    static func retryCompletion(_ completion: PopopxLocalAICompletion, incoming: String) -> PopopxLocalAICompletion {
        let hint = PopopxParrotGuard.retryHint(incoming: incoming)
        return PopopxLocalAICompletion(
            prompt: hint + completion.prompt,
            compactPrompt: completion.compactPrompt.map { hint + $0 },
            maxTokens: completion.maxTokens
        )
    }
}

// MARK: - Parrot guard

/// Field report 2026-12-10 (MNN-Pocket-0.3B): the contact asked 「明天上午你几点有时间？」 and the
/// suggested draft came back 「明天上午你几点有时间？我来给你点。」 — the question parroted back
/// with a tail bolted on. The compact prompt asks the small model not to do this; this guard is
/// the enforcement layer. A draft is a parrot when, after punctuation/space/case folding, it
/// equals the contact's message, or opens with it, or reproduces at least 70 % of it as one
/// contiguous run. Below `minimumPeerChars` only the exact-equality rule applies — agreeing with
/// a short proposal naturally repeats most of it, and the parrot failure mode lives well above
/// that length (parity with the shared Kotlin guard's `MIN_PEER_CHARS`). The composer retries
/// once on a hit with a corrective hint and then ships the deterministic fallback — the user is
/// never handed their own words back.
enum PopopxParrotGuard {
    /// The share of the contact's normalized message that may reappear in a draft. Kept as a
    /// percentage so the boundary (exactly 70 %) is an integer comparison, not a float toss-up.
    static let overlapThresholdPercent = 70

    /// The substance floor for the prefix/overlap rules, mirroring the Kotlin guard's
    /// `MIN_PEER_CHARS`. Below this many normalized characters only an exact echo flags: a
    /// reply to 「明天三点见？」 such as 「好的，明天三点见。」 is an answer, not a parrot.
    static let minimumPeerChars = 8

    static func intercepts(_ raw: String, echoing incoming: String) -> Bool {
        let target = normalized(incoming)
        let reply = normalized(raw)
        guard !target.isEmpty, !reply.isEmpty else { return false }
        if reply == target { return true }
        guard target.count >= minimumPeerChars else { return false }
        if reply.hasPrefix(target) { return true }
        return longestCommonRun(reply, target) * 100 >= target.count * overlapThresholdPercent
    }

    /// The deterministic lane, in the contact's language: a fixed acknowledgement that quotes
    /// nothing, contains no commitment of times, places or money, and is provably not a parrot
    /// of the incoming message.
    static func fallbackReply(incoming: String) -> String {
        usesChinese(incoming) ? "收到，我稍后回复你。" : "Got it — I'll get back to you shortly."
    }

    static func usesChinese(_ text: String) -> Bool {
        text.unicodeScalars.contains { (0x4E00...0x9FFF).contains($0.value) }
    }

    /// The one retry after a hit runs the same template with this line at the head. It names
    /// both rejection families — parroting (Kotlin parity: the shared guard's retry prompt) and
    /// the canned assistant register the small tier drifts into (field report 2026-12-11) —
    /// because whichever guard fired, the retry sees the same header and the resident model may
    /// have changed between attempts. Language follows the incoming message, like the fallback.
    static func retryHint(incoming: String) -> String {
        usesChinese(incoming)
            ? "上一次的回复不合格，已被拦截：不要重复对方的问句，严禁「我来给你建议/别怕/我懂你」等套话，用第一人称直接回答。\n"
            : "Your previous draft was rejected: do not repeat the other person's question, and never use canned phrases like \"let me give you a suggestion / don't be afraid / I understand you\" — answer directly in the first person.\n"
    }

    /// Longest contiguous run shared by both strings (character-wise) — the "重合" measure: the
    /// longest stretch of the contact's sentence that survived into the draft.
    private static func longestCommonRun(_ a: String, _ b: String) -> Int {
        let x = Array(a)
        let y = Array(b)
        guard !x.isEmpty, !y.isEmpty else { return 0 }
        var previous = Array(repeating: 0, count: y.count + 1)
        var best = 0
        for i in 1...x.count {
            var current = Array(repeating: 0, count: y.count + 1)
            for j in 1...y.count where x[i - 1] == y[j - 1] {
                current[j] = previous[j - 1] + 1
                if current[j] > best { best = current[j] }
            }
            previous = current
        }
        return best
    }

    /// Case-folded, punctuation/whitespace/symbol-free form both sides compare in.
    private static func normalized(_ text: String) -> String {
        var out = ""
        for ch in text where !isSkippable(ch) {
            out.append(contentsOf: ch.lowercased())
        }
        return out
    }

    private static func isSkippable(_ ch: Character) -> Bool {
        ch.unicodeScalars.allSatisfy {
            CharacterSet.whitespacesAndNewlines.contains($0)
                || CharacterSet.punctuationCharacters.contains($0)
                || CharacterSet.symbols.contains($0)
        }
    }
}

// MARK: - Natural voice guard

/// Field report 2026-12-11 (MNN-Pocket-0.3B): the suggested draft answered 「10点怎么？我来给你
/// 个轻松的建议，别怕，我懂你。」 — canned assistant boilerplate in the owner's voice. The
/// compact prompt bans the register up front; this guard is the output-side enforcement, so a
/// draft carrying the phrases never reaches the whisper bar or the wire: the composer retries
/// once with the corrective hint and then falls back deterministically, like the parrot lane.
/// The list stays narrow — the brief's three phrases plus the observed drift family — because a
/// false positive silently replaces a legitimate drafted sentence.
enum PopopxNaturalVoiceGuard {
    static let cannedPhrases = [
        "我来给你建议", "我给你点建议", "轻松的建议", "别怕", "我懂你",
        "let me give you a suggestion", "let me give you some advice", "let me give you advice",
        "a gentle suggestion", "don't be afraid", "don’t be afraid", "i understand you",
    ]

    static func intercepts(_ raw: String) -> Bool {
        let lowered = raw.lowercased()
        return cannedPhrases.contains { lowered.contains($0) }
    }
}

// MARK: - Coordinator

/// One staged Auto-Reply draft, as the whisper bar renders it. Keyed by conversation, so the bar
/// under chat A can never show the suggestion produced for chat B.
struct PopopxAutoReplySuggestion: Identifiable, Equatable {
    var id: Int64 { contactId }
    let contactId: Int64
    let recipient: String
    let body: String
    let trigger: PopopxAutoReplyDraftTrigger
}

/// One history line with its speaker. `fromOwner` is `chatDir.sent`: the prompt labels every
/// line with its side, and without the label the model cannot tell who said what. `at` is the
/// item timestamp when the resolver has one; the capacity windows use it to demote cross-day
/// chatter, and a missing value counts as fresh (tests and older call sites stay timestamp-free).
struct PopopxAutoReplyHistoryLine: Equatable, Sendable {
    let text: String
    let fromOwner: Bool
    let at: Date?

    init(text: String, fromOwner: Bool, at: Date? = nil) {
        self.text = text
        self.fromOwner = fromOwner
        self.at = at
    }
}

/// Field report 2026-12-11 (MNN-Pocket-0.3B): in a multi-turn meeting thread the draft answered
/// 「10点怎么？我来给你个轻松的建议，别怕，我懂你。」 — off the conversation and in canned
/// assistant boilerplate. A 0.3B model drowns when the prompt carries too much old chatter, so
/// the history slice scales with model capacity instead of a fixed five lines: the compact tier
/// walks newest-first up to 8 lines, freshly preferring the last 6 hours and letting at most 2
/// cross-day (>12 h) lines through; the broad tier keeps the last 16 for Qwen3 1.7B/4B. The walk
/// also launders stray auto-reply markers out of history and drops old auto-replies that carry
/// canned boilerplate, so the model never gets to imitate its own past mistakes.
enum PopopxAutoReplyHistoryWindow {
    static let compactLimit = 8
    static let broadLimit = 16
    static let staleAfter: TimeInterval = 12 * 60 * 60
    static let staleAllowance = 2

    /// Newest-first walk capped at `compactLimit`. The freshness preference falls out of the
    /// cap: when the last 6 hours fill the window by themselves, the older mid-band lines are
    /// never reached; when the conversation paused, mid-band and up to `staleAllowance`
    /// cross-day lines backfill so the thread still has context. The walk skips beyond the
    /// allowance instead of stopping, because an old thread's newest lines are all stale and the
    /// pair nearest to now is exactly what should survive.
    static func compact(_ history: [PopopxAutoReplyHistoryLine], now: Date) -> [PopopxAutoReplyHistoryLine] {
        var picked: [PopopxAutoReplyHistoryLine] = []
        var staleSeen = 0
        for line in history.reversed() {
            guard picked.count < compactLimit else { break }
            if let at = line.at, now.timeIntervalSince(at) > staleAfter {
                guard staleSeen < staleAllowance else { continue }
                staleSeen += 1
            }
            picked.append(line)
        }
        return picked.reversed()
    }

    static func broad(_ history: [PopopxAutoReplyHistoryLine]) -> [PopopxAutoReplyHistoryLine] {
        Array(history.suffix(broadLimit))
    }

    /// History hygiene for the resolver: an owner line this assistant sent carries the marker
    /// tag, which is display noise in a prompt — strip it. When the de-marked line is still
    /// canned boilerplate from an earlier auto-reply, drop the line entirely (the model would
    /// otherwise imitate it). A message the human typed that happens to contain a canned phrase
    /// has no marker and passes untouched — only our own old drafts are filtered.
    static func hygienic(_ line: PopopxAutoReplyHistoryLine) -> PopopxAutoReplyHistoryLine? {
        guard line.fromOwner, PopopxAutoReplyComposer.carriesMarker(line.text) else { return line }
        let body = line.text
            .replacingOccurrences(of: PopopxAutoReplyComposer.markerTag, with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !body.isEmpty else { return nil }
        guard !PopopxNaturalVoiceGuard.intercepts(body) else { return nil }
        return PopopxAutoReplyHistoryLine(text: body, fromOwner: true, at: line.at)
    }
}

/// What the decision needs to know about one conversation, resolved through a seam so tests can
/// hand over facts without building a `ChatModel`.
struct PopopxAutoReplyChatFacts: Equatable {
    let recipientName: String
    let history: [PopopxAutoReplyHistoryLine]
}

@MainActor
enum PopopxAutoReplyChatFactsResolver {
    static func live(_ contactId: Int64) -> PopopxAutoReplyChatFacts? {
        guard let chat = ChatModel.shared.getContactChat(contactId),
              case let .direct(contact) = chat.chatInfo,
              !contact.chatDeleted, !chat.chatInfo.contactCard,
              chat.chatInfo.sendMsgEnabled,
              !PopopxSystemChatFilter.hides(chat.chatInfo, refs: ChatModel.shared.systemConfigChatRefs())
        else { return nil }
        let history = chat.chatItems.suffix(40)
            .compactMap { item -> PopopxAutoReplyHistoryLine? in
                guard item.meta.itemDeleted == nil, !item.isDeletedContent,
                      let text = item.content.msgContent?.text, !text.isEmpty else { return nil }
                return PopopxAutoReplyHistoryWindow.hygienic(
                    PopopxAutoReplyHistoryLine(text: text, fromOwner: item.chatDir.sent, at: item.meta.itemTs)
                )
            }
        return PopopxAutoReplyChatFacts(recipientName: chat.chatInfo.chatViewName, history: Array(history))
    }
}

/// Watches incoming direct-chat lines, decides, and either stages a draft in the whisper bar or
/// sends the reply itself. Holds no calendar and no file access by construction — the only inputs
/// are the incoming text, a capacity-windowed slice of chat history, and the settings blob.
///
/// Threading contract: this class is cheap bookkeeping on the main actor; the inference itself
/// runs in a detached `.utility` task (see `generateDraft`). Chat events never wait on the model.
@MainActor
final class PopopxAutoReplyCoordinator {
    static let shared = PopopxAutoReplyCoordinator()

    private let store: PopopxAutoReplyStore
    private let defaults: UserDefaults
    private let nowProvider: () -> Date
    private let factsProvider: (Int64) -> PopopxAutoReplyChatFacts?
    private let membershipProvider: () -> Bool
    private let generator: @Sendable (String, [PopopxAutoReplyHistoryLine], PopopxAutoReplySettings, String?, String?, Date) async -> String?
    /// The calendar helper's busy summary, resolved on the main actor before the generation task
    /// takes the turn — so the detached lane receives a plain string and never touches EventKit.
    private let scheduleProvider: @MainActor @Sendable () async -> String?
    /// The conversation's reply persona, one sanitized line, resolved on the main actor for the
    /// same reason: the detached lane receives a string, never the store.
    private let personaProvider: @MainActor (Int64) -> String?
    private let sender: (String, Int64) async -> PopopxAssistantMessageSender.Outcome
    private let stage: (PopopxAutoReplySuggestion) -> Void
    /// One turn per conversation at a time. While a turn runs, later lines collapse into a single
    /// pending slot that the running turn adopts before its next generation, and a result the
    /// newer line superseded is discarded instead of staged — the latest message wins, a burst
    /// costs at most the turn in flight plus one more, and parallel generations never fan out.
    /// Honest limit: a turn already inside the C++ bridge cannot be aborted; only its result is
    /// dropped.
    private var inFlight: Set<Int64> = []
    private var latestPending: [Int64: String] = [:]

    init(
        store: PopopxAutoReplyStore? = nil,
        defaults: UserDefaults = .standard,
        now: (() -> Date)? = nil,
        facts: ((Int64) -> PopopxAutoReplyChatFacts?)? = nil,
        membership: (() -> Bool)? = nil,
        generator: (@Sendable (String, [PopopxAutoReplyHistoryLine], PopopxAutoReplySettings, String?, String?, Date) async -> String?)? = nil,
        schedule: (@MainActor @Sendable () async -> String?)? = nil,
        persona: (@MainActor (Int64) -> String?)? = nil,
        sender: ((String, Int64) async -> PopopxAssistantMessageSender.Outcome)? = nil,
        stage: ((PopopxAutoReplySuggestion) -> Void)? = nil
    ) {
        self.store = store ?? .shared
        self.defaults = defaults
        nowProvider = now ?? { Date() }
        factsProvider = facts ?? { contactId in PopopxAutoReplyChatFactsResolver.live(contactId) }
        membershipProvider = membership ?? { PopopxMembershipGate.shared.allows(.sendMessage) }
        self.generator = generator ?? { incoming, history, settings, scheduleContext, personaInstruction, now in
            await PopopxAutoReplyComposer.generate(
                incoming: incoming,
                history: history,
                settings: settings,
                scheduleContext: scheduleContext,
                personaInstruction: personaInstruction,
                now: now
            )
        }
        scheduleProvider = schedule ?? { @MainActor in await PopopxLocalCalendarBridge.shared.schedulePromptContext() }
        personaProvider = persona ?? { contactId in
            PopopxReplyPersonaStore.shared.instruction(for: contactId)
        }
        self.sender = sender ?? { text, contactId in
            await PopopxAssistantMessageSender.send(text, toContactId: contactId)
        }
        self.stage = stage ?? { suggestion in PopopxCopilotModel.shared.stageAutoDraft(suggestion) }
    }

    /// The mount point's entry. Cheap pre-filters only; the decision happens in the task.
    func observeIncoming(contactId: Int64, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        // Machine envelopes (`::popopx_sys::`, broadcast carriers) are not conversation; a draft
        // replying to a protocol line would be noise at best.
        guard !trimmed.hasPrefix("::"), !trimmed.hasPrefix("PPXBC1|") else { return }
        Task { @MainActor [weak self] in
            await self?.handle(contactId: contactId, text: trimmed)
        }
    }

    /// The testable turn. Everything the decision reads is a parameter or an injected seam.
    func handle(contactId: Int64, text: String) async {
        guard !inFlight.contains(contactId) else {
            latestPending[contactId] = text
            return
        }
        inFlight.insert(contactId)
        defer {
            inFlight.remove(contactId)
            latestPending[contactId] = nil
        }
        var incoming = text
        while true {
            if let newer = latestPending[contactId] {
                latestPending[contactId] = nil
                incoming = newer
            }
            guard let facts = factsProvider(contactId) else { return }
            let now = nowProvider()
            let calendar = Calendar.current
            let minuteOfDay = calendar.component(.hour, from: now) * 60 + calendar.component(.minute, from: now)
            let recent = PopopxAutoReplyLoopLedger.recentSends(contactId: contactId, now: now, defaults: defaults)
            let evaluation = PopopxAutoReplyPolicy.Evaluation(
                settings: store.settings,
                contactId: contactId,
                text: incoming,
                now: now,
                minuteOfDay: minuteOfDay,
                recentAutoSends: recent,
                membershipAllowed: membershipProvider()
            )
            switch PopopxAutoReplyPolicy.decide(evaluation) {
            case .silent:
                return
            case let .draft(trigger):
                guard let body = await generateDraft(incoming, facts: facts, contactId: contactId, now: now) else { return }
                // A newer line arrived while the engine ran: its turn supersedes this one, and a
                // stale draft must never surface.
                if latestPending[contactId] != nil { continue }
                stage(PopopxAutoReplySuggestion(contactId: contactId, recipient: facts.recipientName, body: body, trigger: trigger))
                return
            case .autoSend:
                guard let body = await generateDraft(incoming, facts: facts, contactId: contactId, now: now) else { return }
                if latestPending[contactId] != nil { continue }
                // Re-read the gate immediately before the send: membership can lapse between the
                // decision and the generation, and when it has, the draft tier is still allowed.
                guard membershipProvider() else {
                    stage(PopopxAutoReplySuggestion(contactId: contactId, recipient: facts.recipientName, body: body, trigger: .globalDefault))
                    return
                }
                let outgoing = PopopxAutoReplyComposer.outgoing(body, settings: store.settings)
                switch await sender(outgoing, contactId) {
                case .sent, .queued:
                    PopopxAutoReplyLoopLedger.noteSend(contactId: contactId, at: now, defaults: defaults)
                case .failed:
                    stage(PopopxAutoReplySuggestion(contactId: contactId, recipient: facts.recipientName, body: body, trigger: .sendFailed))
                    return
                }
                // A message that arrived during the send still deserves its own answer.
                if latestPending[contactId] != nil { continue }
                return
            }
        }
    }

    /// Generation runs off the main actor by contract: the engine parks a thread for seconds, and
    /// parking a cooperative-pool worker — or worse, the main thread at its caller's isolation —
    /// is what stalled send status, receipts and list refreshes in the field (2026-12-10). The
    /// detached utility task owns the turn; the coordinator awaits only its value.
    private func generateDraft(_ text: String, facts: PopopxAutoReplyChatFacts, contactId: Int64, now: Date) async -> String? {
        let generator = self.generator
        let settings = store.settings
        let history = facts.history
        let scheduleContext = await scheduleProvider()
        let personaInstruction = personaProvider(contactId)
        let raw = await Task.detached(priority: .utility) {
            await generator(text, history, settings, scheduleContext, personaInstruction, now)
        }.value
        guard let raw else { return nil }
        let body = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return body.isEmpty ? nil : body
    }
}

// MARK: - Copy

enum PopopxAutoReplyCopy {
    static let title = NSLocalizedString("Auto-Reply", comment: "auto-reply entry and page title")
    static let subtitle = NSLocalizedString("Drafts, whitelist, roles and quiet hours.", comment: "auto-reply entry subtitle")
    static let modeTitle = NSLocalizedString("Mode", comment: "auto-reply settings section")
    static let modeDraft = NSLocalizedString("Draft mode", comment: "auto-reply mode option")
    static let modeOff = NSLocalizedString("Off", comment: "auto-reply mode option")
    static let modeFooter = NSLocalizedString("Drafts appear in the whisper bar; you send them with one tap.", comment: "auto-reply mode footer")
    static let whitelistTitle = NSLocalizedString("Auto-send whitelist", comment: "auto-reply settings section")
    static let whitelistFooter = NSLocalizedString("Only these contacts receive replies the assistant sends on its own. Everything else stays a draft.", comment: "auto-reply whitelist footer")
    static let addContact = NSLocalizedString("Add a contact", comment: "auto-reply whitelist action")
    static let whitelistEmpty = NSLocalizedString("No contacts on the whitelist yet.", comment: "auto-reply whitelist empty")
    static let roleTitle = NSLocalizedString("Assistant role", comment: "auto-reply settings section")
    static let roleProfessional = NSLocalizedString("Professional assistant", comment: "auto-reply role")
    static let roleFriend = NSLocalizedString("Friend tone", comment: "auto-reply role")
    static let roleSupport = NSLocalizedString("On-duty support", comment: "auto-reply role")
    static let customTitle = NSLocalizedString("Extra instructions", comment: "auto-reply settings section")
    static let customFooter = NSLocalizedString("Appended to every draft. Optional.", comment: "auto-reply custom prompt footer")
    static let normsTitle = NSLocalizedString("Reply norms", comment: "auto-reply settings section")
    static let addRule = NSLocalizedString("Add a rule", comment: "auto-reply norms action")
    static let resetRules = NSLocalizedString("Reset to default rules", comment: "auto-reply norms action")
    static let quietTitle = NSLocalizedString("Quiet hours", comment: "auto-reply settings section")
    static let quietFooter = NSLocalizedString("No auto-send while quiet; drafts still appear.", comment: "auto-reply quiet footer")
    static let fromLabel = NSLocalizedString("From", comment: "auto-reply quiet window start")
    static let toLabel = NSLocalizedString("To", comment: "auto-reply quiet window end")
    static let markerTitle = NSLocalizedString("Assistant marker", comment: "auto-reply settings section")
    static let markerFooter = NSLocalizedString("Auto-sent replies carry a marker so another assistant never answers them.", comment: "auto-reply marker footer")
    static let suggestionLabel = NSLocalizedString("Auto-Reply suggestion", comment: "auto-reply suggestion card label")
    static let triggerRisky = NSLocalizedString("Kept as a draft: the message mentions money, codes or private plans.", comment: "auto-reply downgrade reason")
    static let triggerQuiet = NSLocalizedString("Kept as a draft: quiet hours are on.", comment: "auto-reply downgrade reason")
    static let triggerLoop = NSLocalizedString("Kept as a draft: the assistant paused after three automatic replies.", comment: "auto-reply downgrade reason")
    static let triggerSendFailed = NSLocalizedString("Kept as a draft: the automatic send did not go through.", comment: "auto-reply downgrade reason")
    static let chatTitle = NSLocalizedString("Auto-Reply in this chat", comment: "auto-reply per-chat override")
    static let followGlobal = NSLocalizedString("Follow global", comment: "auto-reply override option")
    static let privacyFooter = NSLocalizedString("Drafts use the on-device model only. With the calendar helper on, only busy hours join the prompt as local context; event details never leave this phone.", comment: "auto-reply privacy footer")

    static func triggerCaption(_ trigger: PopopxAutoReplyDraftTrigger) -> String? {
        switch trigger {
        case .globalDefault, .forcedPerChat: nil
        case .risky: triggerRisky
        case .quietHours: triggerQuiet
        case .loopBreaker: triggerLoop
        case .sendFailed: triggerSendFailed
        }
    }
}

// MARK: - Contact directory

@MainActor
enum PopopxAutoReplyContactDirectory {
    struct Entry: Identifiable {
        let id: Int64
        let name: String
    }

    static func contacts() -> [Entry] {
        var seen = Set<Int64>()
        var entries: [Entry] = []
        for chat in ChatModel.shared.chats {
            guard case let .direct(contact) = chat.chatInfo,
                  !contact.chatDeleted, !chat.chatInfo.contactCard
            else { continue }
            guard seen.insert(contact.contactId).inserted else { continue }
            let name = chat.chatInfo.chatViewName
            guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { continue }
            entries.append(Entry(id: contact.contactId, name: name))
        }
        return entries.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    static func name(for contactId: Int64) -> String? {
        contacts().first { $0.id == contactId }?.name
    }
}

// MARK: - Settings page

struct PopopxAutoReplySettingsView: View {
    @ObservedObject private var store: PopopxAutoReplyStore
    @State private var newRule = ""

    @MainActor
    init(store: PopopxAutoReplyStore? = nil) {
        _store = ObservedObject(wrappedValue: store ?? .shared)
    }

    var body: some View {
        List {
            modeSection
            whitelistSection
            roleSection
            customSection
            normsSection
            quietSection
            markerSection
            Section {
                Text(PopopxAutoReplyCopy.privacyFooter)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
        }
        .navigationTitle(PopopxAutoReplyCopy.title)
        .navigationBarTitleDisplayMode(.inline)
    }

    // MARK: Mode

    private var modeSection: some View {
        Section {
            Picker(PopopxAutoReplyCopy.modeTitle, selection: $store.settings.mode) {
                Text(PopopxAutoReplyCopy.modeOff).tag(PopopxAutoReplySettings.Mode.off)
                Text(PopopxAutoReplyCopy.modeDraft).tag(PopopxAutoReplySettings.Mode.draft)
            }
            .pickerStyle(.segmented)
        } header: {
            Text(PopopxAutoReplyCopy.modeTitle)
        } footer: {
            Text(PopopxAutoReplyCopy.modeFooter)
        }
    }

    // MARK: Whitelist

    private var whitelistSection: some View {
        Section {
            if store.settings.whitelist.isEmpty {
                Text(PopopxAutoReplyCopy.whitelistEmpty)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            ForEach(store.settings.whitelist.sorted(), id: \.self) { contactId in
                HStack {
                    Text(verbatim: PopopxAutoReplyContactDirectory.name(for: contactId) ?? String(contactId))
                        .font(PopopxType.body)
                    Spacer()
                    Button(PopopxAutoReplyCopy.modeOff) {
                        store.settings.setWhitelisted(false, contactId: contactId)
                    }
                    .font(PopopxType.caption)
                    .buttonStyle(.borderless)
                }
            }
            NavigationLink(PopopxAutoReplyCopy.addContact) {
                PopopxAutoReplyWhitelistPicker(store: store)
            }
            .font(PopopxType.body)
        } header: {
            Text(PopopxAutoReplyCopy.whitelistTitle)
        } footer: {
            Text(PopopxAutoReplyCopy.whitelistFooter)
        }
    }

    // MARK: Role

    private var roleSection: some View {
        Section(PopopxAutoReplyCopy.roleTitle) {
            Picker(PopopxAutoReplyCopy.roleTitle, selection: $store.settings.role) {
                Text(PopopxAutoReplyCopy.roleProfessional).tag(PopopxAutoReplySettings.Role.professional)
                Text(PopopxAutoReplyCopy.roleFriend).tag(PopopxAutoReplySettings.Role.friend)
                Text(PopopxAutoReplyCopy.roleSupport).tag(PopopxAutoReplySettings.Role.support)
            }
            .pickerStyle(.inline)
            .labelsHidden()
        }
    }

    private var customSection: some View {
        Section {
            TextEditor(text: $store.settings.customPrompt)
                .font(PopopxType.body)
                .frame(minHeight: 72)
        } header: {
            Text(PopopxAutoReplyCopy.customTitle)
        } footer: {
            Text(PopopxAutoReplyCopy.customFooter)
        }
    }

    // MARK: Norms

    private var normsSection: some View {
        Section {
            ForEach(Array(store.settings.norms.enumerated()), id: \.offset) { index, _ in
                TextField(PopopxAutoReplyCopy.normsTitle, text: Binding(
                    get: { index < store.settings.norms.count ? store.settings.norms[index] : "" },
                    set: { value in
                        if index < store.settings.norms.count { store.settings.norms[index] = value }
                    }
                ))
                .font(PopopxType.body)
            }
            .onDelete { offsets in
                store.settings.norms.remove(atOffsets: offsets)
            }
            HStack {
                TextField(PopopxAutoReplyCopy.addRule, text: $newRule)
                    .font(PopopxType.body)
                Button(PopopxAutoReplyCopy.addRule) {
                    let rule = newRule.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !rule.isEmpty else { return }
                    store.settings.norms.append(rule)
                    newRule = ""
                }
                .font(PopopxType.caption)
                .buttonStyle(.borderless)
                .disabled(newRule.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            Button(PopopxAutoReplyCopy.resetRules) {
                store.settings.norms = PopopxAutoReplySettings.defaultNorms
            }
            .font(PopopxType.caption)
        } header: {
            Text(PopopxAutoReplyCopy.normsTitle)
        }
    }

    // MARK: Quiet hours

    private var quietSection: some View {
        Section {
            Toggle(PopopxAutoReplyCopy.quietTitle, isOn: $store.settings.quietEnabled)
                .font(PopopxType.body)
            if store.settings.quietEnabled {
                DatePicker(
                    PopopxAutoReplyCopy.fromLabel,
                    selection: timeBinding($store.settings.quietStartMinute),
                    displayedComponents: .hourAndMinute
                )
                DatePicker(
                    PopopxAutoReplyCopy.toLabel,
                    selection: timeBinding($store.settings.quietEndMinute),
                    displayedComponents: .hourAndMinute
                )
            }
        } header: {
            Text(PopopxAutoReplyCopy.quietTitle)
        } footer: {
            Text(PopopxAutoReplyCopy.quietFooter)
        }
    }

    private var markerSection: some View {
        Section {
            Toggle(PopopxAutoReplyCopy.markerTitle, isOn: $store.settings.markerEnabled)
                .font(PopopxType.body)
        } header: {
            Text(PopopxAutoReplyCopy.markerTitle)
        } footer: {
            Text(PopopxAutoReplyCopy.markerFooter)
        }
    }

    /// Minutes-of-day in, a `Date` the picker can show out. Keeps the stored value stable across
    /// time zones: only the wall-clock fields are read back.
    private func timeBinding(_ minutes: Binding<Int>) -> Binding<Date> {
        Binding(
            get: {
                var components = DateComponents()
                components.hour = minutes.wrappedValue / 60
                components.minute = minutes.wrappedValue % 60
                return Calendar.current.date(from: components) ?? Date()
            },
            set: { date in
                let parts = Calendar.current.dateComponents([.hour, .minute], from: date)
                minutes.wrappedValue = (parts.hour ?? 0) * 60 + (parts.minute ?? 0)
            }
        )
    }
}

struct PopopxAutoReplyWhitelistPicker: View {
    @ObservedObject private var store: PopopxAutoReplyStore

    @MainActor
    init(store: PopopxAutoReplyStore? = nil) {
        _store = ObservedObject(wrappedValue: store ?? .shared)
    }

    var body: some View {
        List {
            ForEach(PopopxAutoReplyContactDirectory.contacts()) { entry in
                Button {
                    store.settings.setWhitelisted(!store.settings.isWhitelisted(entry.id), contactId: entry.id)
                } label: {
                    HStack {
                        Text(verbatim: entry.name)
                            .font(PopopxType.body)
                            .foregroundStyle(PopopxPalette.label)
                        Spacer()
                        if store.settings.isWhitelisted(entry.id) {
                            Image(systemName: "checkmark")
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.label)
                        }
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
        .navigationTitle(PopopxAutoReplyCopy.addContact)
        .navigationBarTitleDisplayMode(.inline)
    }
}

/// The per-chat switch the conversation sheet mounts. Three states, none of which can bypass the
/// whitelist: follow the global page, silence this chat, or force the draft tier here.
struct PopopxAutoReplyChatOverridePicker: View {
    @ObservedObject private var store: PopopxAutoReplyStore
    let contactId: Int64?

    @MainActor
    init(contactId: Int64?, store: PopopxAutoReplyStore? = nil) {
        self.contactId = contactId
        _store = ObservedObject(wrappedValue: store ?? .shared)
    }

    var body: some View {
        if let contactId {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                Text(PopopxAutoReplyCopy.chatTitle)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Picker(PopopxAutoReplyCopy.chatTitle, selection: binding(contactId)) {
                    Text(PopopxAutoReplyCopy.followGlobal).tag(nil as PopopxAutoReplySettings.ChatOverride?)
                    Text(PopopxAutoReplyCopy.modeOff).tag(PopopxAutoReplySettings.ChatOverride.off as PopopxAutoReplySettings.ChatOverride?)
                    Text(PopopxAutoReplyCopy.modeDraft).tag(PopopxAutoReplySettings.ChatOverride.draft as PopopxAutoReplySettings.ChatOverride?)
                }
                .pickerStyle(.menu)
                .labelsHidden()
            }
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
        }
    }

    private func binding(_ contactId: Int64) -> Binding<PopopxAutoReplySettings.ChatOverride?> {
        Binding(
            get: { store.settings.override(for: contactId) },
            set: { store.settings.setOverride($0, for: contactId) }
        )
    }
}
