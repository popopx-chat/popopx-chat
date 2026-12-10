//
//  PopopxLocalAIRouting.swift
//  POPOPX (iOS)
//
//  The local inference ladder: Mac Node → Apple native FoundationModels → Alibaba MNN on this
//  phone → deterministic rules. Nothing in this file touches the network and nothing uploads:
//  every rung either runs on the phone or hands the request to the user's own bonded Mac.
//
//  The ladder has one asymmetry that the type system keeps honest: the Mac Node cannot return
//  a sentence inline (its answers arrive later as conversation cards), so text composition can
//  only start at Apple. The Mac rung is therefore a *dispatch* target for deep analysis, and
//  the router models it as a state row plus an explicit `sendToMac` seam, never as a text
//  engine. Auto mode degrades Apple → MNN → rules; a pinned tier starts at that rung and keeps
//  degrading downward, which is why pinning MNN never silently answers from Apple.
//

import Foundation

// MARK: - Tiers

/// One rung of the ladder. Raw values are persisted, so renaming one resets a pinned policy.
enum PopopxLocalAITier: String, CaseIterable, Codable, Sendable, Identifiable {
    case macNode = "mac_node"
    case appleNative = "apple_native"
    case mnnOnDevice = "mnn_on_device"
    case rulesFallback = "rules_fallback"

    var id: String { rawValue }

    /// Lower rank = preferred. Persisted indirectly by `PopopxLocalAIPolicy`.
    var rank: Int {
        switch self {
        case .macNode: 0
        case .appleNative: 1
        case .mnnOnDevice: 2
        case .rulesFallback: 3
        }
    }

    var title: String {
        switch self {
        case .macNode: NSLocalizedString("Mac Node", comment: "local AI tier")
        case .appleNative: NSLocalizedString("Apple Native", comment: "local AI tier")
        case .mnnOnDevice: NSLocalizedString("MNN On-Device", comment: "local AI tier")
        case .rulesFallback: NSLocalizedString("Rules engine", comment: "local AI tier")
        }
    }

    var symbol: String {
        switch self {
        case .macNode: "desktopcomputer"
        case .appleNative: "apple.intelligence"
        case .mnnOnDevice: "cpu"
        case .rulesFallback: "function"
        }
    }
}

// MARK: - Policy

/// What the user pinned on the engines page. `auto` is the default and the only mode that may
/// start at Apple without being asked.
enum PopopxLocalAIPolicy: Equatable, Sendable {
    case auto
    case preferred(PopopxLocalAITier)

    var storageValue: String {
        switch self {
        case .auto: "auto"
        case let .preferred(tier): "preferred:" + tier.rawValue
        }
    }

    init?(storageValue: String) {
        if storageValue == "auto" {
            self = .auto
            return
        }
        let prefix = "preferred:"
        guard storageValue.hasPrefix(prefix),
              let tier = PopopxLocalAITier(rawValue: String(storageValue.dropFirst(prefix.count)))
        else { return nil }
        self = .preferred(tier)
    }

    /// The first rung this policy allows. A pinned Mac starts at Apple because the Mac cannot
    /// compose text; a pinned rules tier allows no engine at all.
    var startRank: Int {
        switch self {
        case .auto: PopopxLocalAITier.appleNative.rank
        case let .preferred(tier):
            switch tier {
            case .macNode, .appleNative: PopopxLocalAITier.appleNative.rank
            case .mnnOnDevice: PopopxLocalAITier.mnnOnDevice.rank
            case .rulesFallback: PopopxLocalAITier.rulesFallback.rank
            }
        }
    }
}

/// UserDefaults persistence for the pinned tier. One key, one string.
enum PopopxLocalAISettings {
    static let policyKey = "popopx.localai.policy"

    static func policy(defaults: UserDefaults = .standard) -> PopopxLocalAIPolicy {
        guard let raw = defaults.string(forKey: policyKey),
              let policy = PopopxLocalAIPolicy(storageValue: raw)
        else { return .auto }
        return policy
    }

    static func setPolicy(_ policy: PopopxLocalAIPolicy, defaults: UserDefaults = .standard) {
        defaults.set(policy.storageValue, forKey: policyKey)
    }
}

// MARK: - Engine vocabulary

/// What one rung reports right now. Reasons are already user-facing copy — engines localize
/// them at the source so the view never has to translate a raw error.
enum PopopxLocalAIEngineState: Equatable, Sendable {
    case ready(note: String?)
    case unavailable(reason: String)

    var isReady: Bool {
        if case .ready = self { return true }
        return false
    }

    var note: String? {
        if case let .ready(note) = self { return note }
        return nil
    }

    var reason: String? {
        if case let .unavailable(reason) = self { return reason }
        return nil
    }
}

/// One text-generation request. Instructions travel inside the prompt on purpose: the MNN C
/// API applies its chat template to a single user turn, so a separate system slot would be
/// honored by Apple and silently dropped by MNN — one prompt keeps both rungs equivalent.
struct PopopxLocalAICompletion: Sendable {
    let prompt: String
    /// The compact variant for the small on-device model (MNN-Pocket). A 0.3B model's attention
    /// drowns under the full rule inventory and it parrots the latest line instead of answering
    /// it (field report 2026-12-10); this template keeps the same inputs in a high-contrast
    /// shape. Rungs whose resident model is not the small one ignore it.
    let compactPrompt: String?
    let maxTokens: Int

    init(prompt: String, compactPrompt: String? = nil, maxTokens: Int = 256) {
        self.prompt = prompt
        self.compactPrompt = compactPrompt
        self.maxTokens = maxTokens
    }
}

struct PopopxLocalAIAnswer: Equatable, Sendable {
    let text: String
    let tier: PopopxLocalAITier
}

/// The seam each text-composing rung implements. `state()` is cheap and side-effect free;
/// `complete` returns nil rather than throwing, because a rung that cannot answer is a
/// degradation event, not an error the user must see.
protocol PopopxLocalTextEngine: Sendable {
    var tier: PopopxLocalAITier { get }
    func state() async -> PopopxLocalAIEngineState
    func complete(_ completion: PopopxLocalAICompletion) async -> String?
}

// MARK: - Router

/// Walks the ladder once per request and returns the first real sentence. Ordering is fixed by
/// engine order (Apple before MNN); the policy only decides where the walk starts.
final class PopopxLocalAIRouter: Sendable {
    static let shared = PopopxLocalAIRouter()

    typealias PolicyProvider = @Sendable () -> PopopxLocalAIPolicy
    typealias MacNodeStateProvider = @Sendable () async -> PopopxLocalAIEngineState

    let engines: [any PopopxLocalTextEngine]
    private let policyProvider: PolicyProvider
    private let macNodeState: MacNodeStateProvider

    init(
        engines: [any PopopxLocalTextEngine] = [PopopxAppleFoundationEngine(), PopopxMNNEngine()],
        policy: @escaping PolicyProvider = { PopopxLocalAISettings.policy() },
        macNodeState: @escaping MacNodeStateProvider = { await PopopxLocalAIRouter.liveMacNodeState() }
    ) {
        self.engines = engines.sorted { $0.tier.rank < $1.tier.rank }
        self.policyProvider = policy
        self.macNodeState = macNodeState
    }

    /// The engines this policy allows, in preference order.
    func plan() -> [any PopopxLocalTextEngine] {
        let start = policyProvider().startRank
        return engines.filter { $0.tier.rank >= start }
    }

    /// First ready engine that produces a non-empty sentence, or nil when the floor is rules.
    /// Every answer crosses `PopopxThinkingStrip` first, so a rung whose visible body is only
    /// reasoning degrades the walk instead of leaking a draft.
    func complete(_ completion: PopopxLocalAICompletion) async -> PopopxLocalAIAnswer? {
        for engine in plan() {
            guard await engine.state().isReady else { continue }
            guard let raw = await engine.complete(completion) else { continue }
            guard let text = PopopxThinkingStrip.clean(raw) else { continue }
            return PopopxLocalAIAnswer(text: text, tier: engine.tier)
        }
        return nil
    }

    /// The engines page's four rows, ladder order. Rules are always ready: they are the floor,
    /// not a fallback that can itself fail.
    func reports() async -> [PopopxLocalAIEngineReport] {
        var reports: [PopopxLocalAIEngineReport] = [
            PopopxLocalAIEngineReport(tier: .macNode, state: await macNodeState()),
        ]
        for engine in engines {
            reports.append(PopopxLocalAIEngineReport(tier: engine.tier, state: await engine.state()))
        }
        reports.append(PopopxLocalAIEngineReport(tier: .rulesFallback, state: .ready(note: nil)))
        return reports
    }

    /// Live Mac rung: bonded node present and its transport ready to carry a command.
    @MainActor
    static func liveMacNodeState() -> PopopxLocalAIEngineState {
        let manager = DiscoverSubscriptionManager.shared
        guard let contactId = manager.nodeContactId,
              let chat = ChatModel.shared.getContactChat(contactId)
        else {
            return .unavailable(reason: NSLocalizedString("No Mac node is paired.", comment: "local AI tier state"))
        }
        guard chat.chatInfo.contact?.sndReady == true else {
            return .unavailable(reason: NSLocalizedString("The paired Mac is offline.", comment: "local AI tier state"))
        }
        return .ready(note: manager.binding?.deviceLabel)
    }
}

struct PopopxLocalAIEngineReport: Equatable, Sendable {
    let tier: PopopxLocalAITier
    let state: PopopxLocalAIEngineState
}

// MARK: - Thinking-strip guard

/// The model must never hand its reasoning to a contact. The bridge disables thinking at the
/// template level (`PopopxMNNBridge.mm`), and the prompts ask for the final reply only, but this
/// is the enforcement layer for both misses: a `<think>` block (closed, cut off mid-stream, or a
/// lone closer left by the prompt template), and bare English meta-analysis followed by the real
/// reply — measured on device 2026-12-10, where "Okay, let's see. The user wants…" reached the
/// contact ahead of the Chinese answer. Every rung's output crosses this cleaner; a body that is
/// empty after cleaning returns nil so the ladder degrades instead of shipping a reasoning draft.
enum PopopxThinkingStrip {
    static func clean(_ raw: String) -> String? {
        var text = removingTaggedBlocks(raw)
        text = truncatingUnclosedThinking(text)
        text = droppingOrphanCloserPrefix(text)
        text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        return removingUntaggedReasoning(text)
    }

    // MARK: Tagged blocks

    private static let pairedThinkRegex = try? NSRegularExpression(
        pattern: "<think(?:\\s[^>]*)?>.*?</think\\s*>",
        options: [.caseInsensitive, .dotMatchesLineSeparators]
    )

    private static func removingTaggedBlocks(_ text: String) -> String {
        guard let regex = pairedThinkRegex else { return text }
        let range = NSRange(text.startIndex..., in: text)
        return regex.stringByReplacingMatches(in: text, options: [], range: range, withTemplate: "\n")
    }

    /// An open tag with no closer is a stream cut off inside its reasoning: nothing after it can
    /// be trusted as an answer.
    private static func truncatingUnclosedThinking(_ text: String) -> String {
        var searchStart = text.startIndex
        while searchStart < text.endIndex,
              let hit = text.range(of: "<think", options: .caseInsensitive, range: searchStart..<text.endIndex)
        {
            let boundary = hit.upperBound
            if boundary == text.endIndex || !text[boundary].isLetter {
                return String(text[..<hit.lowerBound])
            }
            searchStart = boundary
        }
        return text
    }

    /// The disabled-thinking template can leave a lone closer at the head of the completion;
    /// everything before the last one is the (empty) block's leftovers.
    private static func droppingOrphanCloserPrefix(_ text: String) -> String {
        guard let hit = text.range(
            of: "</think>",
            options: [.caseInsensitive, .backwards],
            range: text.startIndex..<text.endIndex
        ) else { return text }
        return String(text[hit.upperBound...])
    }

    // MARK: Untagged reasoning

    /// Phrases that are task meta-analysis, not something a drafted chat reply would say.
    private static let strictPhrases = [
        "the user", "user wants", "user said", "user asks", "user is asking", "user's message",
        "checks the rules", "check the rules", "according to the rules", "the rules say",
        "draft a reply", "draft the reply", "let me draft", "i'm drafting", "i am drafting",
        "thinking process", "chain of thought", "analysis:", "reasoning:",
        "final answer", "final reply",
        "let's see", "let me think",
        "i should", "i need to", "we need to",
        "reply in chinese", "reply in english", "respond in chinese", "respond in english",
        "keep it short", "keep it friendly", "keep it professional", "keep it polite",
    ]

    /// Filler vocabulary of drafting meta-talk. A leading answer line saturated with it is the
    /// reasoning paragraph's tail, not the reply (e.g. "The tone should be warm and casual.").
    private static let metaVocabulary: Set<String> = [
        "user", "users", "reply", "replies", "respond", "responds", "draft", "drafts",
        "message", "messages", "language", "rules", "tone", "owner", "checks", "analysis",
        "reasoning", "thinking", "think", "chinese", "english", "answer", "words", "mention",
        "friendly", "polite", "casual", "formal", "concise", "brief", "warm", "short",
        "should", "must", "need", "needs", "keep", "avoid",
    ]

    /// Chinese drafting meta-talk. Qwen3 reasons in the prompt's language, so a Chinese prompt
    /// leaks Chinese CoT — measured on device 2026-12-10: "好的，用户发来一条消息…语气要友好…
    /// 不超过80字". These phrases are essentially never a chat reply's own words, so one hit is
    /// enough to disqualify the line.
    private static let strictChineseMarkers = [
        "语气", "口吻", "措辞", "字数", "账户主人", "私人聊天", "保持简洁", "符合要求",
        "确保符合", "不超过", "作为助手", "作为账户", "用户发来", "用户想要", "用户希望",
        "回复对方", "进行分析",
    ]

    /// Structure/analysis words that legit replies can occasionally use; three distinct hits
    /// (or two on an answer lead) mark the line.
    private static let weakChineseMarkers = [
        "用户", "对方", "询问", "邀请", "回应", "首先", "其次", "然后", "比如", "例如",
        "氛围", "得体", "委婉",
    ]

    private static let answerLabels = [
        "final reply", "final answer", "so i'll say", "so the reply", "my reply", "my response",
        "回复如下", "答复如下", "最终回复", "最终答复", "思考过程",
        "reply", "answer", "response", "draft", "回复", "答复",
    ]

    private static func removingUntaggedReasoning(_ text: String) -> String? {
        let lines = text.components(separatedBy: .newlines)
        var lastReasoning = -1
        for (index, line) in lines.enumerated() where isReasoningLine(line) {
            lastReasoning = index
        }
        guard lastReasoning >= 0 else { return text }
        var answer = Array(lines[(lastReasoning + 1)...])
        // Drop leading meta filler; a label line may carry the answer after its colon.
        while let first = answer.first {
            let trimmed = first.trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty {
                answer.removeFirst()
            } else if let remainder = labelRemainder(trimmed) {
                answer.removeFirst()
                if !remainder.isEmpty {
                    answer.insert(remainder, at: 0)
                    break
                }
            } else if isWeakMetaLine(trimmed) {
                answer.removeFirst()
            } else {
                break
            }
        }
        let body = answer.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        let unwrapped = unwrappingQuotes(body)
        return unwrapped.isEmpty ? nil : unwrapped
    }

    private static func isReasoningLine(_ line: String) -> Bool {
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty else { return false }
        if labelRemainder(trimmed) != nil { return false }
        if isCJKDominant(trimmed) {
            if strictChineseMarkers.contains(where: { trimmed.contains($0) }) { return true }
            return weakChineseMarkers.filter { trimmed.contains($0) }.count >= 3
        }
        let lowered = trimmed.lowercased()
        if strictPhrases.contains(where: { lowered.contains($0) }) { return true }
        return metaTokens(in: lowered).intersection(metaVocabulary).count >= 3
    }

    /// A "Final reply: …" style label; nil when the line is not one, "" when the label stands
    /// alone, otherwise the text after the colon.
    private static func labelRemainder(_ line: String) -> String? {
        let lowered = line.lowercased()
        guard lowered.count == line.count else { return nil }
        for stem in answerLabels where lowered.hasPrefix(stem) {
            var rest = line.dropFirst(stem.count)
            if rest.lowercased().hasPrefix(" is") { rest = rest.dropFirst(3) }
            guard let colon = rest.firstIndex(where: { $0 == ":" || $0 == "：" }) else { return nil }
            guard rest[..<colon].allSatisfy(\.isWhitespace) else { return nil }
            return String(rest[rest.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
        }
        return nil
    }

    private static func isWeakMetaLine(_ line: String) -> Bool {
        if isCJKDominant(line) {
            return weakChineseMarkers.filter { line.contains($0) }.count >= 2
        }
        return metaTokens(in: line.lowercased()).intersection(metaVocabulary).count >= 2
    }

    private static func metaTokens(in lowered: String) -> Set<String> {
        var tokens: Set<String> = []
        var current = ""
        for scalar in lowered.unicodeScalars {
            if CharacterSet.letters.contains(scalar) {
                current.unicodeScalars.append(scalar)
            } else if !current.isEmpty {
                tokens.insert(current)
                current = ""
            }
        }
        if !current.isEmpty { tokens.insert(current) }
        return tokens
    }

    private static func isCJKDominant(_ line: String) -> Bool {
        var letters = 0
        var cjk = 0
        for scalar in line.unicodeScalars where CharacterSet.letters.contains(scalar) {
            letters += 1
            if isCJK(scalar) { cjk += 1 }
        }
        return letters > 0 && cjk * 2 > letters
    }

    private static func isCJK(_ scalar: Unicode.Scalar) -> Bool {
        (UInt32(0x3400)...UInt32(0x4DBF)).contains(scalar.value)
            || (UInt32(0x4E00)...UInt32(0x9FFF)).contains(scalar.value)
            || (UInt32(0xF900)...UInt32(0xFAFF)).contains(scalar.value)
    }

    private static func unwrappingQuotes(_ text: String) -> String {
        let pairs: [(Character, Character)] = [("\"", "\""), ("“", "”"), ("「", "」"), ("『", "』")]
        for (open, close) in pairs where text.count >= 2 && text.first == open && text.last == close {
            return String(text.dropFirst().dropLast()).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return text
    }
}

// MARK: - Free chat

/// The Jarvis bar's non-calendar fallback: when the eco assistant has no proposal and no
/// sentence for a turn, the ladder answers the message itself. Instructions ride in the prompt
/// (see `PopopxLocalAICompletion`); the reply stays a whisper-bar sentence, never a bubble.
enum PopopxLocalAIFreeChat {
    /// `personaInstruction` is the chat's reply persona — one sanitized line from
    /// `PopopxReplyPersonaStore`, resolved on the main actor by the caller. It sits between the
    /// standing instructions and the clock line, so tone binds before any rule or context.
    static func prompt(for text: String, history: [String], now: Date = Date(), personaInstruction: String? = nil) -> String {
        let replyLanguage = PopopxHealthBriefLanguage.current() == .zh ? "Simplified Chinese" : "English"
        let context = history.suffix(5).joined(separator: "\n")
        var sections = [
            """
            You are the owner's (我（机主）) offline assistant inside a private messenger. You answer \
            the owner directly in \(replyLanguage), in at most 120 words, in the first person. You \
            cannot run tools, send messages, or change settings; if the owner asks for an action, \
            say the exact command form the app understands. Never invent facts about the owner's \
            calendar. Never repeat, paraphrase or mimic the lines above — they are context, not a \
            draft to continue. The current local time line below is authoritative: never propose, \
            accept or agree to a moment already in the past relative to it, and never invent \
            specific times, places or commitments — when the owner has not fixed one, ask or say \
            you will check the schedule. Do not reason out loud: output only the final answer, \
            with no analysis or thinking steps.
            """
        ]
        if let personaInstruction {
            sections.append("当前会话的回复角色（语气与边界必须遵守）：\(personaInstruction)")
        }
        sections.append(PopopxAutoReplyComposer.timeContextLine(now: now))
        sections.append("Recent conversation (may be empty):\n\(context.isEmpty ? "(none)" : context)")
        sections.append("\(PopopxAutoReplyComposer.ownerTag)\(text)\n\(PopopxAutoReplyComposer.ownerAnchorTag)")
        return sections.joined(separator: "\n\n")
    }

    static func reply(to text: String, history: [String], now: Date = Date(), personaInstruction: String? = nil) async -> String? {
        let completion = PopopxLocalAICompletion(
            prompt: prompt(for: text, history: history, now: now, personaInstruction: personaInstruction),
            maxTokens: 220
        )
        guard let raw = await PopopxLocalAIRouter.shared.complete(completion)?.text else { return nil }
        let body = PopopxAutoReplyComposer.stripLeadingAnchor(raw)
        return body.isEmpty ? nil : body
    }
}
