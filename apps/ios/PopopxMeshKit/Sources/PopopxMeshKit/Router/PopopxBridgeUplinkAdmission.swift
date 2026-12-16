import Foundation

/// Who takes an offline send whose recipient is past the direct range.
///
/// The rule lives next to the router because the router is the one that either floods the carrier or
/// parks the message; the app's composer only reads the answer. Written as a function rather than
/// inlined in the decision table so the two cannot drift apart — the island that queued a message
/// nothing could flush until its own internet returned is what that drift cost.
public enum PopopxBridgeUplinkAdmission {
    /// `prediction` is module 5's reachability verdict for the recipient, `networkConnected` is
    /// `NWPathMonitor`'s (nil = it has not reported yet) and `bridgeUplinkAvailable` is
    /// `PopopxMessageRouter.bridgeUplinkAvailable` for the same peer.
    ///
    /// Online is excluded on purpose: while the public network works, SMP is Scenario A's first leg and
    /// the uplink would only race it with a copy the bridge may not need. Nil is included because the
    /// router reads "unknown" as "not connected" (`isConnected()` at `PopopxMessageRouter.swift`) and
    /// an island whose path monitor has not reported is still an island.
    public static func takesUplink(
        prediction: PopopxBluetoothPrediction,
        networkConnected: Bool?,
        bridgeUplinkAvailable: Bool
    ) -> Bool {
        guard case .peerOutOfRange = prediction else { return false }
        guard networkConnected != true else { return false }
        return bridgeUplinkAvailable
    }
}
