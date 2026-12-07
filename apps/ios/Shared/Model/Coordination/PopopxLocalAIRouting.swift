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
    let maxTokens: Int

    init(prompt: String, maxTokens: Int = 256) {
        self.prompt = prompt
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
    func complete(_ completion: PopopxLocalAICompletion) async -> PopopxLocalAIAnswer? {
        for engine in plan() {
            guard await engine.state().isReady else { continue }
            guard let raw = await engine.complete(completion) else { continue }
            let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { continue }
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

// MARK: - Free chat

/// The Jarvis bar's non-calendar fallback: when the eco assistant has no proposal and no
/// sentence for a turn, the ladder answers the message itself. Instructions ride in the prompt
/// (see `PopopxLocalAICompletion`); the reply stays a whisper-bar sentence, never a bubble.
enum PopopxLocalAIFreeChat {
    static func prompt(for text: String, history: [String]) -> String {
        let replyLanguage = PopopxHealthBriefLanguage.current() == .zh ? "Simplified Chinese" : "English"
        let context = history.suffix(5).joined(separator: "\n")
        return """
        You are the offline assistant inside a private messenger. Answer the user's message \
        directly in \(replyLanguage), in at most 120 words. You cannot run tools, send messages, \
        or change settings; if the user asks for an action, say the exact command form the app \
        understands. Never invent facts about the user's calendar.

        Recent conversation (may be empty):
        \(context.isEmpty ? "(none)" : context)

        User: \(text)
        """
    }

    static func reply(to text: String, history: [String]) async -> String? {
        let completion = PopopxLocalAICompletion(
            prompt: prompt(for: text, history: history),
            maxTokens: 220
        )
        return await PopopxLocalAIRouter.shared.complete(completion)?.text
    }
}
