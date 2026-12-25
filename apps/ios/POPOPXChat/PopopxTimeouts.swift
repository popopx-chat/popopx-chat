//
//  PopopxTimeouts.swift
//  POPOPXChat
//
//  One ledger for the waits this app stacks at the chat-core boundary, so a watchdog can never
//  grow above the wait it guards. Every row names the wait it bounds and where that wait lives;
//  moving a number here means changing the conversation with the core, not a cosmetic knob.
//

import Foundation

/// The deadline ledger for the FFI boundary and the decode stack.
///
/// Rows were measured against the shipped core, not chosen for taste:
/// - `ffiInternalMicros` is the core's own receive wait (`API.swift:140`, `MESSAGE_TIMEOUT`).
///   Every send/recv returns by itself before it, so this is the baseline the other rows derive from.
/// - `ffiFence` sits one step above `ffiInternalMicros`: it exists to fail a caller whose thread
///   the core wedged, never to preempt a healthy 15 s wait.
/// - `stackDecodeWatchdog` guards the 16 MB decode thread (`APITypes.swift:110-151`): a decoder
///   that produced nothing for this long is dead, and the caller gets a typed error instead of an
///   unbounded wait. Exact nudges below it would outrun the decode of a large history on an old
///   device; this row is a tolerance, not a target.
///
/// Rows documented here but still living at their original call sites (not routed through the
/// executor yet): the 7.5 ms receive breather and the background-task pair declared in
/// `POPOPXAPI.swift:93-94`, and the node wire delivery deadline
/// (`PopopxSilentSignalingRouter.swift:185`). The retry spacings now come from `PopopxBackoff`
/// (`Shared/Model/Coordination`), which keeps the attempt counts at their call sites.
public enum PopopxTimeouts {
    /// The core's own receive wait, in microseconds (its public `MESSAGE_TIMEOUT`).
    public static let ffiInternalMicros: Int32 = 15_000_000
    /// Outer fence for one command-lane job: above `ffiInternalMicros` on purpose.
    public static let ffiFence: Duration = .seconds(20)
    /// Outer fence for one connect-family command (`apiConnectPlan`, `apiConnect`,
    /// `apiConnectPreparedContact`, `apiConnectPreparedGroup`, `apiConnectContactViaAddress`).
    /// Those commands walk a short link and then the relay/SMP round trips the link names before
    /// the core answers, so a healthy command outlives `ffiFence` — measured: a channel join whose
    /// relays were still connecting when the 20 s fence abandoned it, and a link plan still
    /// waiting at 20 s. This row bounds the whole exchange instead. It is still a fence against a
    /// wedged lane, not a budget: past it the abandoned job may still hold the serial lane and
    /// apply its effect, so the command is never re-issued.
    public static let connectFence: Duration = .seconds(120)
    /// Outer fence for the channel-creation command `apiNewPublicGroup`. Like the connect family
    /// it makes relay round trips before the core answers — it creates the group link, then adds
    /// up to three relays (short-link request, join connection) concurrently — so a healthy
    /// command outlives `ffiFence`: measured on I1, the 20 s fence abandoned the command at
    /// 20.0 s with the creation still in flight. Still a fence against a wedged lane, not a
    /// budget: a fence timeout is not a retryable error, so the abandoned command is never
    /// re-issued.
    public static let channelCreateCommandFence: Duration = .seconds(120)
    /// Outer fence for the contact-link creation command `apiAddContact`. The core mints a PQ
    /// invitation and queues a pending connection, which can outlive `ffiFence`: measured on
    /// Device_B, a healthy `apiAddContact` answered about 29 s after the tap, while the 20 s
    /// fence abandoned it and every retry minted another pending row. Still a fence against a
    /// wedged lane, not a budget: past it the command is never re-issued.
    public static let contactLinkCreateCommandFence: Duration = .seconds(120)
    /// Outer fence for the contact-link creation fallback: one `apiAddContact` through
    /// `PopopxCreationFailover` may issue up to three attempts behind
    /// `contactLinkCreateCommandFence` plus backoff (about 385 s worst case). The screen's
    /// spinner must cover the whole chain, not expire in 15 s while a healthy mint is in flight.
    public static let contactLinkCreateFence: Duration = .seconds(420)
    /// Outer fence for the onboarding local profile/conditions commands (`createActiveUser`,
    /// `apiAcceptConditions`, `apiSetServerOperators`). They are local database writes, but on a
    /// cold Low Power Mode launch the first encrypted write/key generation can outlive the 20 s
    /// single-wait fence. This row sits above the 30 s onboarding watchdog so the watchdog sees
    /// the slow call instead of the lane abandoning it first.
    public static let onboardingCommandFence: Duration = .seconds(40)
    /// Outer fence for the create-channel fallback, the deadline that ends the "Creating channel"
    /// spinner. The chain it guards is longer than one command: the server read
    /// (`apiGetUserServers`, `ffiFence`), a relay TLS probe round (3 s ceiling), then
    /// `apiNewPublicGroup` through `PopopxCreationFailover` (up to 3 attempts, each behind
    /// `channelCreateCommandFence`, with backoff) — about 385 s worst case. Measured: the 15 s
    /// action-gate default expired a healthy creation mid-chain and the Retry surface appeared
    /// instead of the link, and a 20 s command fence cut the creation itself short.
    public static let channelCreateFence: Duration = .seconds(420)
    /// A stack-rooted decode that produced no result for this long has wedged its thread.
    public static let stackDecodeWatchdog: Duration = .seconds(10)
    /// Breather between receive iterations when messages are flowing.
    public static let recvPollPause: TimeInterval = 0.0075
    /// Idle poll of a receive lane that is not running.
    public static let recvLaneIdlePoll: TimeInterval = 0.05
    /// Background-task rows, anchored where they are declared today.
    public static let backgroundTaskDelay: TimeInterval = 7.5
    public static let backgroundTaskCeiling: TimeInterval = 15
    /// The AI runtime's own fence around one task, across all three of its lanes. It is not a
    /// wire value: the longest lane (node delivery) settles by its 8 s deadline first, and this
    /// row exists so a wedged adapter can never pin a task-registry entry forever.
    public static let aiTaskDeadline: Duration = .seconds(30)

    /// A `Duration` in seconds, for error messages that must quote the row they came from.
    public static func seconds(_ duration: Duration) -> Double {
        let c = duration.components
        return Double(c.seconds) + Double(c.attoseconds) / 1e18
    }
}

/// The typed failure every deadline in the ledger throws.
public struct PopopxDeadlineExceeded: Error, Equatable, CustomStringConvertible {
    public let operation: String
    public let seconds: Double

    public init(operation: String, seconds: Double) {
        self.operation = operation
        self.seconds = seconds
    }

    public var description: String { "\(operation) exceeded its \(seconds)s deadline" }
}
