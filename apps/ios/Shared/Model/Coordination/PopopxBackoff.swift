//
//  PopopxBackoff.swift
//  POPOPX
//
//  The one retry rhythm value type. Four hand-rolled loops used to carry their own constants —
//  the creation failover (`POPOPXAPI.swift` PopopxCreationFailover), the node wire retry
//  (`PopopxSilentSignalingRouter.swift`), and the two PPX-LINK send loops in
//  `PopopxDeviceSyncManager.swift` — each with slightly different spacing and no jitter. They
//  keep their attempt counts and first-attempt immediacy; only the pause between attempts comes
//  from here now.
//

import Foundation

/// A pure retry policy: what to wait before attempt N. The random source is injected so tests
/// can pin the jittered value, and the type carries no clock of its own.
struct PopopxBackoff: Sendable, Equatable {
    /// The pause before the second attempt.
    var initial: Duration
    /// Growth factor applied per further attempt.
    var multiplier: Double
    /// Upper bound for the base pause, before jitter.
    var maximum: Duration
    /// ± fraction applied around the base pause (`0.15` = ±15%).
    var jitter: Double

    /// What the link-creation failover pauses between its three attempts.
    static let creationFailover = PopopxBackoff(
        initial: .milliseconds(500),
        multiplier: 2,
        maximum: .seconds(2),
        jitter: 0.15
    )

    /// What a connection handshake pauses between its tries (the first tap plus up to two silent
    /// re-issues) while the connecting state stays on screen.
    static let connectFailover = PopopxBackoff(
        initial: .milliseconds(500),
        multiplier: 2,
        maximum: .seconds(2),
        jitter: 0.15
    )

    /// What the node wire's single bounded retry waits before going again.
    static let nodeWireRetry = PopopxBackoff(
        initial: .milliseconds(250),
        multiplier: 1,
        maximum: .milliseconds(250),
        jitter: 0.2
    )

    /// What the PPX-LINK send loops keep between their three datagrams (previously a flat 120 ms).
    static let deviceSyncHandshake = PopopxBackoff(
        initial: .milliseconds(120),
        multiplier: 1,
        maximum: .milliseconds(120),
        jitter: 0
    )

    /// No pause between attempts — for tests that drive other behaviour.
    static let immediate = PopopxBackoff(
        initial: .zero,
        multiplier: 1,
        maximum: .zero,
        jitter: 0
    )

    /// The pause before `attempt` (1-based). The first attempt is immediate by definition, so a
    /// caller that loops `1...attempts` keeps its old shape.
    func delay(beforeAttempt attempt: Int, random: Double = Double.random(in: 0...1)) -> Duration {
        guard attempt > 1 else { return .zero }
        let base = min(
            seconds(initial) * pow(multiplier, Double(attempt - 2)),
            seconds(maximum)
        )
        let clampedRandom = min(max(random, 0), 1)
        let factor = max(0, 1 + jitter * (clampedRandom * 2 - 1))
        return .seconds(base * factor)
    }

    private func seconds(_ duration: Duration) -> Double {
        let c = duration.components
        return Double(c.seconds) + Double(c.attoseconds) / 1e18
    }
}
