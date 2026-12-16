//
//  PopopxNetworkStateMonitorTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Module 5's connectivity rule, proved without a radio.
//
//  Two mesh decisions read this one value: the router's channel choice (online goes SMP, offline goes
//  the radio) and the reverse bridge's registration tick, which registers an island only while the
//  public internet is down. A path that is satisfied over a tunnel therefore does more than mislabel a
//  banner — it silences the island. The device run that found this produced
//  `connected=true interface=other` on a phone with no public route at all, so the rule lives in one
//  pure function and every shape of it is pinned here.
//

import Foundation
import PopopxMeshKit
import Testing

// MARK: - Fakes

/// A path source the test feeds by hand, counting the lifecycles so a refresh is distinguishable from a
/// first start.
private actor RecordingPathSource: PopopxPathProviding {
    private var handler: (@Sendable (PopopxNetworkPath) -> Void)?
    var starts = 0
    var stops = 0

    func startReporting(_ handler: @escaping @Sendable (PopopxNetworkPath) -> Void) async {
        starts += 1
        self.handler = handler
    }

    func stopReporting() async {
        stops += 1
        handler = nil
    }

    func report(_ path: PopopxNetworkPath) async {
        handler?(path)
    }

    func snapshot() -> (starts: Int, stops: Int) { (starts, stops) }
}

private func path(_ interfaces: [PopopxNetworkInterface], satisfied: Bool = true) -> PopopxNetworkPath {
    PopopxNetworkPath.classify(satisfied: satisfied, interfaces: interfaces)
}

// MARK: - The classification rule

@Test("A satisfied path with no public interface behind it is refused")
func virtualOnlyPathsAreNotInternet() {
    let virtualOnly: [[PopopxNetworkInterface]] = [[], [.other], [.loopback], [.loopback, .other]]
    for interfaces in virtualOnly {
        let reading = path(interfaces)
        #expect(!reading.isConnected, "\(interfaces) must never read as internet")
        #expect(reading.blockage == .notAvailable)
    }
}

@Test("A public radio still answers, and wins against a tunnel in the same path")
func publicRadioWins() {
    let mixed = path([.other, .cellular, .wifi])
    #expect(mixed.isConnected)
    #expect(mixed.interface == .wifi, "Wi-Fi outranks cellular so the weak-network copy blames the right radio")
    #expect(mixed.interfaces.first == .wifi)

    #expect(path([.cellular]).isConnected)
    #expect(path([.wiredEthernet]).isConnected)
    #expect(path([.other, .cellular]).interface == .cellular)
}

@Test("A dead path keeps the reason the system gave instead of the virtual-interface refusal")
func unsatisfiedReasonSurvives() {
    let reading = PopopxNetworkPath.classify(
        satisfied: false,
        interfaces: [],
        blockage: .cellularDenied
    )
    #expect(!reading.isConnected)
    #expect(reading.blockage == .cellularDenied)
    #expect(reading.displayText == NSLocalizedString("Cellular data access has been denied", comment: ""))
}

// MARK: - The monitor

@Test("The monitor answers now, and the offline edge reaches a subscriber immediately")
func onlineToOfflineEdge() async {
    let source = RecordingPathSource()
    let monitor = NetworkStateMonitor(source: source, clock: .wall, firstReportTimeout: 0)
    await monitor.start()

    let beforeAny = await monitor.isConnectedNow()
    #expect(!beforeAny, "nothing reported yet is not the same as online")

    let changes = await monitor.pathChanges()
    var iterator = changes.makeAsyncIterator()

    await source.report(path([.wifi]))
    let online = await iterator.next()
    #expect(online?.isConnected == true)
    let onlineNow = await monitor.isConnectedNow()
    #expect(onlineNow)

    await source.report(path([], satisfied: false))
    let offline = await iterator.next()
    #expect(offline?.isConnected == false)
    let offlineNow = await monitor.isConnectedNow()
    #expect(!offlineNow)

    await monitor.stop()
}

@Test("A tunnel-only report reaches subscribers as offline, not as connected")
func virtualReportReachesSubscribersAsOffline() async {
    let source = RecordingPathSource()
    let monitor = NetworkStateMonitor(source: source, clock: .wall, firstReportTimeout: 0)
    await monitor.start()

    let changes = await monitor.pathChanges()
    var iterator = changes.makeAsyncIterator()
    await source.report(path([.other]))

    let reading = await iterator.next()
    #expect(reading?.isConnected == false)
    #expect(reading?.interface == .other, "the refused interface stays visible for the log line")
    let tunnelNow = await monitor.isConnectedNow()
    #expect(!tunnelNow)

    await monitor.stop()
}

@Test("Refresh builds a new path source; a monitor nobody started is left alone")
func refreshRebuildsTheSource() async {
    let running = RecordingPathSource()
    let monitor = NetworkStateMonitor(source: running, clock: .wall, firstReportTimeout: 0)
    await monitor.start()
    await monitor.refresh()
    let live = await running.snapshot()
    #expect(live.starts == 2, "the second start is the rebuilt monitor")
    #expect(live.stops == 1)
    await monitor.stop()

    let idle = RecordingPathSource()
    let unstarted = NetworkStateMonitor(source: idle, clock: .wall, firstReportTimeout: 0)
    await unstarted.refresh()
    let cold = await idle.snapshot()
    #expect(cold.starts == 0 && cold.stops == 0)
}
