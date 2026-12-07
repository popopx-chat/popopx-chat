//
//  PopopxAIRuntime.swift
//  POPOPX (iOS)
//
//  One seat for the AI lanes the coordination audit named, so a task does not have to be born
//  twice for each of them. The runtime owns the scheduling shell only — queueing, one deadline,
//  cancellation through the shared task registry — and hands the actual work to an executor.
//
//  Three adapters ride it today:
//  - on-device: `PopopxEcoAssistant.onMessage` (one calendar turn, @MainActor);
//  - mac node: `PopopxSilentSignalingRouter.sendNodeCommand` (the tracked node lane);
//  - bot studio: a `::popopx_sys::` control line through `sendNodeText` (the same readiness
//    queue and status watch every other control signal uses).
//
//  No view switches on this type yet: the events speak `PopopxCoordinationStatus`, and adoption
//  is by the lanes themselves.
//

import Foundation
import POPOPXChat

// MARK: - Lanes

/// Where one AI task actually runs. Each case is a seam that already existed; the runtime only
/// gives them one entry point, one vocabulary and one deadline.
enum PopopxAILane: Hashable, Sendable {
    /// The on-device eco assistant: the same arguments `PopopxEcoAssistant.onMessage` takes.
    case onDevice(prompt: String, history: [String])
    /// A command to the user's bound Mac node, through the tracked node lane.
    case macNode(contactId: Int64, command: PopopxNodeCmd)
    /// A Bot Studio instruction to a bot contact.
    case botStudio(contactId: Int64, prompt: String)
}

/// What one task settles on. Terminal states only — `queued`/`inFlight` belong to the events.
/// `tier` names the local inference rung that produced the answer (Mac node dispatch, Apple,
/// MNN); nil when the lane has no local tier to name (bot studio) or the task only failed.
struct PopopxAITaskResult: Equatable, Sendable {
    let status: PopopxCoordinationStatus
    let note: String?
    let tier: PopopxLocalAITier?

    init(status: PopopxCoordinationStatus, note: String? = nil, tier: PopopxLocalAITier? = nil) {
        self.status = status
        self.note = note
        self.tier = tier
    }
}

/// One event in the task's life, in the shared coordination vocabulary.
struct PopopxAITaskEvent: Equatable, Sendable {
    let status: PopopxCoordinationStatus
    let note: String?
}

// MARK: - Executor seam

/// The adapter seam. The live executor reaches the three real seams; a test injects a fake so
/// scheduling, deadlines and cancellation can be driven without any of them.
protocol PopopxAITaskExecuting: Sendable {
    func execute(_ lane: PopopxAILane) async -> PopopxAITaskResult
}

/// The one line a Bot Studio instruction is.
///
/// The kind string is sender-side: the bot service reads it, this app never parses it back, and
/// every `::popopx_sys::` line is already suppressed from bubbles by `PopopxSysMarker.isSignalText`.
/// Deliberately not a new `PopopxCommerceSignalKind` case — that enum drives exhaustive switches
/// in the commerce router, and Bot Studio has no inbound handler for this device to add yet.
enum PopopxAIBotStudioWire {
    static let kind = "BOT_STUDIO_V1"

    static func wireText(prompt: String) -> String {
        PopopxSysMarker.marker + kind + "::" + prompt
    }
}

// MARK: - Live executor

final class PopopxAILiveExecutor: PopopxAITaskExecuting, @unchecked Sendable {
    typealias OnDeviceSession = @MainActor (String, [String]) async -> PopopxAITaskResult

    private let lock = NSLock()
    private var session: OnDeviceSession?

    init(session: OnDeviceSession? = nil) {
        self.session = session
    }

    /// Installs (or clears) the on-device assistant. nil lets the on-device lane answer with an
    /// honest failure instead of silently pretending the turn ran.
    func attach(_ session: OnDeviceSession?) {
        lock.lock()
        self.session = session
        lock.unlock()
    }

    func execute(_ lane: PopopxAILane) async -> PopopxAITaskResult {
        switch lane {
        case let .onDevice(prompt, history):
            lock.lock()
            let session = self.session
            lock.unlock()
            guard let session else {
                return PopopxAITaskResult(status: .failed(reason: "no on-device assistant session is attached"))
            }
            return await session(prompt, history)
        case let .macNode(contactId, command):
            let delivery = await PopopxSilentSignalingRouter.shared.sendNodeCommand(command, toContactId: contactId)
            return PopopxAITaskResult(status: PopopxCoordinationStatus(nodeDelivery: delivery), tier: .macNode)
        case let .botStudio(contactId, prompt):
            let delivery = await PopopxSilentSignalingRouter.shared.sendNodeText(
                PopopxAIBotStudioWire.wireText(prompt: prompt),
                toContactId: contactId
            )
            return PopopxAITaskResult(status: PopopxCoordinationStatus(nodeDelivery: delivery))
        }
    }

    /// The on-device adapter proper: one `PopopxEcoAssistant.onMessage` turn, read as work state.
    @MainActor
    static func ecoAssistantSession(
        assistant: PopopxEcoAssistant,
        calendar: PopopxEcoCalendarAccess
    ) -> OnDeviceSession {
        { prompt, history in
            let reply = await assistant.onMessage(prompt, history: history, calendar: calendar)
            if let text = reply.text {
                return PopopxAITaskResult(status: .delivered, note: text)
            }
            if !reply.proposals.isEmpty {
                return PopopxAITaskResult(status: .delivered)
            }
            return PopopxAITaskResult(status: .failed(reason: "the assistant produced no answer"))
        }
    }

    /// The default on-device adapter after the local-AI round: one walk down the local ladder
    /// (Apple → MNN → rules). AppDelegate installs it once at launch, so lanes that ride
    /// `.onDevice` — the health brief narrator, any future text consumer — get a real sentence
    /// whenever a local tier is available, and an honest failure when the ladder bottoms out.
    static let localRouterSession: OnDeviceSession = { prompt, _ in
        let completion = PopopxLocalAICompletion(prompt: prompt, maxTokens: 256)
        guard let answer = await PopopxLocalAIRouter.shared.complete(completion) else {
            return PopopxAITaskResult(status: .failed(reason: "no local text engine is available"))
        }
        return PopopxAITaskResult(status: .delivered, note: answer.text, tier: answer.tier)
    }
}

// MARK: - Runtime

actor PopopxAIRuntime {
    static let shared = PopopxAIRuntime()

    struct Request: Sendable {
        let id: String
        let lane: PopopxAILane
        let deadline: Duration

        init(id: String = UUID().uuidString, lane: PopopxAILane, deadline: Duration = PopopxTimeouts.aiTaskDeadline) {
            self.id = id
            self.lane = lane
            self.deadline = deadline
        }
    }

    private let executor: PopopxAITaskExecuting
    private let registry: PopopxTaskRegistry

    init(executor: PopopxAITaskExecuting = PopopxAILiveExecutor(), registry: PopopxTaskRegistry = .shared) {
        self.executor = executor
        self.registry = registry
    }

    /// Installs the on-device assistant session on the live executor; a no-op for a test-injected
    /// executor, which owns its own answers.
    func attachOnDeviceSession(_ session: PopopxAILiveExecutor.OnDeviceSession?) {
        (executor as? PopopxAILiveExecutor)?.attach(session)
    }

    /// Queued immediately, in flight once the adapter starts, then exactly one terminal event.
    /// The returned stream finishes when the task settles, by answer, deadline or cancellation.
    func submit(_ request: Request) async -> AsyncStream<PopopxAITaskEvent> {
        var captured: AsyncStream<PopopxAITaskEvent>.Continuation!
        let stream = AsyncStream<PopopxAITaskEvent> { captured = $0 }
        let continuation = captured!
        continuation.yield(PopopxAITaskEvent(status: .queued, note: nil))

        let executor = self.executor
        let registry = self.registry
        let task = Task {
            continuation.yield(PopopxAITaskEvent(status: .inFlight, note: nil))
            let result = await PopopxAIRuntime.run(request, executor: executor)
            continuation.yield(PopopxAITaskEvent(status: result.status, note: result.note))
            continuation.finish()
            await registry.cancel(request.id)
        }
        await registry.register(request.id, domain: .ai, task: task)
        return stream
    }

    func cancel(_ id: String) async {
        await registry.cancel(id)
    }

    /// Cancels every AI task this runtime owns; a task already finished is a no-op.
    func drain() async {
        await registry.cancel(domain: .ai)
    }

    /// The deadline race. Whichever settles first wins; cancellation of the task itself does not
    /// need to interrupt the adapter, because the alarm child is cancelled alongside it and the
    /// outcome is downgraded to an honest "cancelled" instead of reporting work that was refused.
    private static func run(_ request: Request, executor: PopopxAITaskExecuting) async -> PopopxAITaskResult {
        await withTaskGroup(of: PopopxAITaskResult.self) { group in
            group.addTask {
                await executor.execute(request.lane)
            }
            group.addTask {
                do {
                    try await Task.sleep(for: request.deadline)
                } catch {
                    return PopopxAITaskResult(status: .failed(reason: "cancelled"))
                }
                return PopopxAITaskResult(status: .expired)
            }
            let first = await group.next() ?? PopopxAITaskResult(status: .failed(reason: "no answer"))
            group.cancelAll()
            if Task.isCancelled {
                return PopopxAITaskResult(status: .failed(reason: "cancelled"))
            }
            return first
        }
    }
}
