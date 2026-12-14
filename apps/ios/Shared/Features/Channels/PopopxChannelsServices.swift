//  PopopxChannelsServices.swift
//
//  The three long-lived services behind Channels:
//
//  * `PopopxChannelsPowerMonitor` — Wi-Fi / charging / battery, the inputs of the compute-tip
//    eligibility rule (`PopopxChannelsWorkPolicy`, tested as a pure function);
//  * `PopopxChannelsMirrorService` — owns the ciphertext mirror listener and only runs it while
//    the fan's own policy allows (Wi-Fi, and charging or a confirmed >50% battery) **and** the
//    user turned serving on;
//  * `PopopxChannelsComputeRunner` — the on-device work a compute tip consists of in this build:
//    re-verifying cached ciphertext fragments against the manifest (an integrity sweep) and
//    counting what the mirror relayed, reported to the creator as a signed work frame.
//
//  Transcoding and subtitle generation are reserved wire values, not implemented here: this
//  build performs and reports only work it can actually prove it did on this device.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Foundation
import Network
import UIKit

// MARK: - Power

@MainActor
final class PopopxChannelsPowerMonitor: ObservableObject {
    static let shared = PopopxChannelsPowerMonitor()

    @Published private(set) var isWiFi = false
    @Published private(set) var isCharging = false
    @Published private(set) var batteryLevel: Float = -1

    private let monitor = NWPathMonitor(requiredInterfaceType: .wifi)
    private var started = false

    private init() {}

    func start() {
        guard !started else { return }
        started = true
        UIDevice.current.isBatteryMonitoringEnabled = true
        refreshBattery()
        NotificationCenter.default.addObserver(
            forName: UIDevice.batteryLevelDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.refreshBattery() }
        }
        NotificationCenter.default.addObserver(
            forName: UIDevice.batteryStateDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.refreshBattery() }
        }
        monitor.pathUpdateHandler = { [weak self] path in
            let wifi = path.status == .satisfied && path.usesInterfaceType(.wifi)
            Task { @MainActor in self?.isWiFi = wifi }
        }
        monitor.start(queue: DispatchQueue(label: "popopx.channels.power"))
    }

    private func refreshBattery() {
        let device = UIDevice.current
        batteryLevel = device.batteryLevel
        switch device.batteryState {
        case .charging, .full: isCharging = true
        case .unplugged, .unknown: isCharging = false
        @unknown default: isCharging = false
        }
    }

    var verdict: PopopxChannelsWorkPolicy.Verdict {
        PopopxChannelsWorkPolicy.evaluate(
            isWiFi: isWiFi, isCharging: isCharging,
            batteryLevel: batteryLevel, lowBatteryConfirmed: false
        )
    }
}

// MARK: - Mirror service

@MainActor
final class PopopxChannelsMirrorService: ObservableObject {
    static let shared = PopopxChannelsMirrorService()

    @Published private(set) var isServing = false
    @Published private(set) var port: UInt16?
    @Published private(set) var fragmentsServed = 0
    @Published private(set) var bytesServed: Int64 = 0

    private let server = PopopxChannelMirrorServer()
    private var policyTask: Task<Void, Never>?

    private init() {}

    /// Re-registers every accepted channel with the listener. Called after each ingest; the
    /// server itself copies the manifests under its own lock, so it can answer immediately.
    func refreshManifests() {
        PopopxChannelsStore.shared.loadIfNeeded()
        for record in PopopxChannelsStore.shared.channels {
            server.update(manifest: record.manifest)
        }
    }

    /// Starts serving when the user's switch is on and the device is on Wi-Fi while charging.
    /// The low-battery branch of `PopopxChannelsWorkPolicy` is **not** offered to the server:
    /// background serving on battery is exactly the drain the confirmation exists to prevent,
    /// and a server nobody watches should not rely on a one-time tap.
    func refreshPolicy() {
        PopopxChannelsPowerMonitor.shared.start()
        refreshManifests()
        let monitor = PopopxChannelsPowerMonitor.shared
        let allowed = PopopxChannelsSettings.mirrorEnabled && monitor.isWiFi && monitor.isCharging
        if allowed {
            startIfNeeded()
        } else if isServing {
            stop()
        }
        synchronizeSnapshot()
    }

    private func startIfNeeded() {
        guard !isServing else { return }
        if let assigned = server.start() {
            port = assigned
            isServing = true
        }
    }

    func stop() {
        server.stop()
        isServing = false
        port = nil
    }

    func synchronizeSnapshot() {
        let snapshot = server.snapshot()
        fragmentsServed = snapshot.fragmentsServed
        bytesServed = snapshot.bytesServed
        if let livePort = snapshot.port { port = livePort }
    }

    /// Bytes this phone relayed since a baseline, for the compute work report.
    func relayedBytes(since baseline: Int64) -> Int64 {
        max(0, server.snapshot().bytesServed - baseline)
    }

    func currentRelayedBytes() -> Int64 {
        server.snapshot().bytesServed
    }
}

// MARK: - Compute runner

/// The integrity sweep: read every cached ciphertext fragment of one channel back off disk and
/// check it against the manifest's SHA-256 table. It is real local compute (hashing), it needs no
/// creator cooperation to produce, and the report it yields is verifiable by whoever holds the
/// same manifest.
@MainActor
final class PopopxChannelsComputeRunner: ObservableObject {
    static let shared = PopopxChannelsComputeRunner()

    @Published private(set) var running = false
    @Published private(set) var runningChannelId: String?
    @Published private(set) var fragmentsSwept = 0
    @Published private(set) var startedAtMs: Int64 = 0
    @Published private(set) var lastReport: PopopxChannelsWorkReport?
    @Published private(set) var lastMessage: String = ""

    private var task: Task<Void, Never>?
    private var relayBaseline: Int64 = 0

    private init() {}

    /// Starts a sweep if the policy allows it. The caller passes the user's explicit
    /// confirmation for the >50%-battery branch; the charging branch needs none.
    @discardableResult
    func start(channelId: String, lowBatteryConfirmed: Bool) -> PopopxChannelsWorkPolicy.Verdict {
        PopopxChannelsPowerMonitor.shared.start()
        let monitor = PopopxChannelsPowerMonitor.shared
        let verdict = PopopxChannelsWorkPolicy.evaluate(
            isWiFi: monitor.isWiFi, isCharging: monitor.isCharging,
            batteryLevel: monitor.batteryLevel, lowBatteryConfirmed: lowBatteryConfirmed
        )
        if case .refused = verdict { return verdict }
        guard !running else { return verdict }
        running = true
        runningChannelId = channelId
        fragmentsSwept = 0
        startedAtMs = Int64(Date().timeIntervalSince1970 * 1_000)
        lastMessage = ""
        PopopxChannelsMirrorService.shared.refreshPolicy()
        relayBaseline = PopopxChannelsMirrorService.shared.currentRelayedBytes()

        task = Task { [weak self] in
            guard let self else { return }
            let store = PopopxChannelsStore.shared
            store.loadIfNeeded()
            guard let record = store.record(channelId: channelId) else {
                await MainActor.run { [weak self] in self?.finishSilently() }
                return
            }
            var swept = 0
            for video in record.manifest.body.videos {
                for index in 0..<video.fragmentCount {
                    if Task.isCancelled { break }
                    let url = PopopxChannelsStore.cipherURL(
                        channelId: channelId, videoId: video.videoId, index: index
                    )
                    if let data = try? Data(contentsOf: url),
                       let expected = PopopxChannelFragmentCrypto.expectedHashHex(video: video, index: index),
                       PopopxChannelFragmentCrypto.sha256Hex(data) == expected {
                        swept += 1
                    }
                    if swept % 4 == 0 {
                        let value = swept
                        await MainActor.run { [weak self] in self?.fragmentsSwept = value }
                        await Task.yield()
                    }
                }
            }
            let finalCount = swept
            await MainActor.run { [weak self] in
                self?.fragmentsSwept = finalCount
            }
        }
        return verdict
    }

    /// Stops the sweep, sends the signed work report to the creator and keeps a local copy.
    @discardableResult
    func stopAndReport() async -> Bool {
        guard running, let channelId = runningChannelId else { return false }
        task?.cancel()
        task = nil
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let relayed = PopopxChannelsMirrorService.shared.relayedBytes(since: relayBaseline)
        let report = PopopxChannelsWorkReport(
            channelId: channelId,
            workMs: max(0, nowMs - startedAtMs),
            fragmentsSwept: fragmentsSwept,
            bytesRelayed: relayed,
            fromMs: startedAtMs,
            toMs: nowMs
        )
        lastReport = report
        running = false
        runningChannelId = nil
        let delivered = await PopopxChannelsInbox.shared.sendWorkReport(channelId: channelId, report: report)
        lastMessage = delivered ? ChannelsCopy.tipReceiptSent : ChannelsCopy.downloadFailed
        if !delivered {
            PopopxChannelsStore.shared.recordWorkReport(report)
        }
        return delivered
    }

    func cancel() {
        task?.cancel()
        task = nil
        finishSilently()
    }

    private func finishSilently() {
        running = false
        runningChannelId = nil
        fragmentsSwept = 0
    }
}
