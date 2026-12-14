//  PopopxChannelsServices.swift
//
//  The two runtime services behind compute tipping and fragment mirroring:
//
//  * `PopopxChannelPowerMonitor` — Wi-Fi (NWPathMonitor) + charging/battery (UIDevice);
//  * `PopopxChannelMirrorServer` — a tiny loopback/LAN HTTP server that serves ONLY cached,
//    signature-verified ciphertext shards of the current snapshot (`GET /shards/<video>/<index>`);
//  * `PopopxChannelMirrorService` — enforces the compute-tip gate from `PopopxTipsWire`
//    (Wi-Fi required; charging OK; > 50 % battery only after the user's explicit confirmation),
//    starts/stops the server the moment the gate flips, meters relayed bytes and mints
//    `popopx.tips.compute.v1` tickets once a window clears the 1 MiB floor.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Combine
import Foundation
import Network
import os
import UIKit

// MARK: - Power monitor

@MainActor
final class PopopxChannelPowerMonitor: ObservableObject {
    static let shared = PopopxChannelPowerMonitor()

    @Published private(set) var onWifi = false
    @Published private(set) var charging = false
    @Published private(set) var batteryPercent: Int?

    private let pathMonitor = NWPathMonitor()
    private let pathQueue = DispatchQueue(label: "com.popopx.channels.power")
    private var started = false
    private var observers: [NSObjectProtocol] = []

    private init() {}

    var status: PopopxComputeTipDeviceStatus {
        PopopxComputeTipDeviceStatus(onWifi: onWifi, charging: charging, batteryPercent: batteryPercent)
    }

    func start() {
        guard !started else { return }
        started = true

        pathMonitor.pathUpdateHandler = { [weak self] path in
            let wifi = path.status == .satisfied && path.usesInterfaceType(.wifi)
            DispatchQueue.main.async {
                MainActor.assumeIsolated {
                    self?.onWifi = wifi
                }
            }
        }
        pathMonitor.start(queue: pathQueue)

        UIDevice.current.isBatteryMonitoringEnabled = true
        refreshBattery()
        let center = NotificationCenter.default
        observers.append(center.addObserver(
            forName: UIDevice.batteryStateDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.refreshBattery() }
        })
        observers.append(center.addObserver(
            forName: UIDevice.batteryLevelDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.refreshBattery() }
        })
    }

    func refreshBattery() {
        let state = UIDevice.current.batteryState
        charging = state == .charging || state == .full
        let level = UIDevice.current.batteryLevel
        if level < 0 {
            batteryPercent = nil
        } else {
            batteryPercent = Int((Double(level) * 100).rounded())
        }
    }
}

// MARK: - Mirror server

/// Serves cached encrypted shards over HTTP/1.1. The catalog is fixed at construction time, so a
/// request can only ever name a shard that exists in the verified snapshot; the bytes come from
/// the cache directory and must match the snapshot's declared ciphertext length.
final class PopopxChannelMirrorServer: @unchecked Sendable {
    private let shardsByVideo: [String: [PopopxChannelShard]]
    private let onServed: (@Sendable (Int64) -> Void)?
    private let queue = DispatchQueue(label: "com.popopx.channels.mirror.listener")
    private let connectionQueue = DispatchQueue(label: "com.popopx.channels.mirror.connections", attributes: .concurrent)
    private let lock = NSLock()
    private var listener: NWListener?
    private var resolvedPort: UInt16?
    private var stopped = false

    init(videos: [PopopxChannelVideo], onServed: (@Sendable (Int64) -> Void)? = nil) {
        var map: [String: [PopopxChannelShard]] = [:]
        for video in videos {
            map[video.id] = video.shards
        }
        shardsByVideo = map
        self.onServed = onServed
    }

    var port: UInt16? {
        lock.lock()
        defer { lock.unlock() }
        return resolvedPort
    }

    /// Start listening on an ephemeral TCP port; returns the bound port.
    func start() async throws -> UInt16 {
        let parameters = NWParameters.tcp
        parameters.allowLocalEndpointReuse = true
        let newListener = try NWListener(using: parameters, on: .any)

        let readyBox = PortReadyBox()
        newListener.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                guard let rawPort = newListener.port?.rawValue else { return }
                self?.lock.lock()
                self?.resolvedPort = rawPort
                self?.lock.unlock()
                readyBox.resume(.success(rawPort))
            case let .failed(error):
                readyBox.resume(.failure(error))
            default:
                break
            }
        }
        newListener.newConnectionHandler = { [weak self] connection in
            self?.handle(connection)
        }
        lock.lock()
        listener = newListener
        lock.unlock()
        newListener.start(queue: queue)

        return try await withCheckedThrowingContinuation { continuation in
            readyBox.install(continuation)
        }
    }

    func stop() {
        lock.lock()
        let current = listener
        listener = nil
        resolvedPort = nil
        stopped = true
        lock.unlock()
        current?.cancel()
    }

    // MARK: Connection handling

    private func handle(_ connection: NWConnection) {
        connection.start(queue: connectionQueue)
        receive(connection, buffer: Data())
    }

    private func receive(_ connection: NWConnection, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8_192) { [weak self] data, _, isComplete, error in
            var accumulated = buffer
            if let data { accumulated.append(data) }
            if let headerEnd = accumulated.range(of: Data("\r\n\r\n".utf8)) {
                self?.respond(connection, header: accumulated.subdata(in: 0..<headerEnd.lowerBound))
                return
            }
            if accumulated.count > 16_384 || isComplete || error != nil {
                self?.send(connection, status: "400 Bad Request", body: Data())
                return
            }
            self?.receive(connection, buffer: accumulated)
        }
    }

    private func respond(_ connection: NWConnection, header: Data) {
        guard let text = String(data: header, encoding: .utf8),
              let requestLine = text.split(separator: "\r\n", maxSplits: 1, omittingEmptySubsequences: false).first else {
            send(connection, status: "400 Bad Request", body: Data())
            return
        }
        let parts = requestLine.split(separator: " ", omittingEmptySubsequences: false)
        guard parts.count >= 2 else {
            send(connection, status: "400 Bad Request", body: Data())
            return
        }
        let method = String(parts[0])
        guard method == "GET" else {
            send(connection, status: "400 Bad Request", body: Data())
            return
        }
        var path = String(parts[1])
        if let query = path.firstIndex(of: "?") { path = String(path[..<query]) }
        let segments = path.split(separator: "/", omittingEmptySubsequences: true).map(String.init)
        guard segments.count == 3, segments[0] == "shards",
              let index = Int(segments[2]),
              let shards = shardsByVideo[segments[1]],
              let shard = shards.first(where: { $0.index == index }) else {
            send(connection, status: "404 Not Found", body: Data())
            return
        }
        let url = PopopxChannelsStore.shardFileURL(videoId: segments[1], shard: shard)
        guard let body = try? Data(contentsOf: url), Int64(body.count) == shard.bytes else {
            send(connection, status: "404 Not Found", body: Data())
            return
        }
        send(connection, status: "200 OK", body: body, contentType: "application/octet-stream")
    }

    private func send(_ connection: NWConnection, status: String, body: Data, contentType: String? = nil) {
        var head = "HTTP/1.1 \(status)\r\n"
        head += "Content-Length: \(body.count)\r\n"
        head += "Connection: close\r\n"
        if let contentType { head += "Content-Type: \(contentType)\r\n" }
        head += "\r\n"
        var payload = Data(head.utf8)
        payload.append(body)
        connection.send(content: payload, completion: .contentProcessed { [weak self] _ in
            connection.cancel()
            if status == "200 OK", !body.isEmpty {
                self?.onServed?(Int64(body.count))
            }
        })
    }
}

private final class PortReadyBox: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<UInt16, Error>?
    private var pending: Result<UInt16, Error>?

    func install(_ continuation: CheckedContinuation<UInt16, Error>) {
        lock.lock()
        if let pending {
            lock.unlock()
            continuation.resume(with: pending)
        } else {
            self.continuation = continuation
            lock.unlock()
        }
    }

    func resume(_ result: Result<UInt16, Error>) {
        lock.lock()
        if let continuation {
            self.continuation = nil
            lock.unlock()
            continuation.resume(with: result)
        } else if pending == nil {
            pending = result
            lock.unlock()
        } else {
            lock.unlock()
        }
    }
}

// MARK: - Mirror service

@MainActor
final class PopopxChannelMirrorService: ObservableObject {
    static let shared = PopopxChannelMirrorService()

    @Published private(set) var running = false
    @Published private(set) var port: UInt16?
    @Published private(set) var fragmentsServed = 0
    @Published private(set) var bytesServed: Int64 = 0
    @Published private(set) var needsBatteryConfirmation = false
    @Published private(set) var blocker: PopopxComputeTipBlocker?

    private let store = PopopxChannelsStore.shared
    private let power = PopopxChannelPowerMonitor.shared
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")
    private var server: PopopxChannelMirrorServer?
    private var batteryConfirmed = false
    private var windowBytes: Int64 = 0
    private var windowStartedMs: Int64 = 0
    private var cancellables: Set<AnyCancellable> = []
    private var observing = false

    private init() {}

    var gateResult: PopopxComputeTipGateResult {
        popopxComputeTipDecision(status: power.status, confirmedLowBattery: batteryConfirmed)
    }

    var relayedTotalText: String {
        PopopxTipsWire.relaySizeText(bytes: store.computeRelayedBytes)
    }

    func startObservingIfNeeded() {
        guard !observing else { return }
        observing = true
        power.start()
        Publishers.CombineLatest3(power.$onWifi, power.$charging, power.$batteryPercent)
            .receive(on: RunLoop.main)
            .sink { [weak self] _, _, _ in
                Task { @MainActor in self?.evaluateRunningState() }
            }
            .store(in: &cancellables)
        store.$channels
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                Task { @MainActor in self?.catalogChanged() }
            }
            .store(in: &cancellables)
        if store.computeTipEnabled {
            evaluateRunningState()
        }
    }

    /// User pressed Start (or Re-check). Returns the gate decision after applying it.
    @discardableResult
    func requestStart(confirmedLowBattery: Bool = false) -> PopopxComputeTipDecision {
        startObservingIfNeeded()
        if confirmedLowBattery { batteryConfirmed = true }
        let result = gateResult
        apply(result)
        return result.decision
    }

    /// User accepted the > 50 % battery confirmation dialog.
    func confirmBatteryAndStart() {
        _ = requestStart(confirmedLowBattery: true)
    }

    func disable() {
        store.setComputeTipEnabled(false)
        batteryConfirmed = false
        needsBatteryConfirmation = false
        blocker = nil
        stopServer()
    }

    func evaluateRunningState() {
        guard store.loadedEnabledFlag() else {
            needsBatteryConfirmation = false
            blocker = nil
            stopServer()
            return
        }
        apply(gateResult)
    }

    private func apply(_ result: PopopxComputeTipGateResult) {
        switch result.decision {
        case .eligible:
            blocker = nil
            needsBatteryConfirmation = false
            if !store.computeTipEnabled { store.setComputeTipEnabled(true) }
            startServerIfNeeded()
        case .needsConfirmation:
            blocker = nil
            needsBatteryConfirmation = true
            stopServer()
        case .ineligible:
            blocker = result.blocker
            needsBatteryConfirmation = false
            if result.blocker == .notCharging { batteryConfirmed = false }
            stopServer()
        }
    }

    private func catalogChanged() {
        guard running || server != nil || store.computeTipEnabled else { return }
        stopServer()
        if store.loadedEnabledFlag() {
            apply(gateResult)
        }
    }

    private func startServerIfNeeded() {
        guard server == nil else { return }
        let newServer = PopopxChannelMirrorServer(videos: store.videos) { [weak self] bytes in
            Task { @MainActor in self?.recordServed(bytes: bytes) }
        }
        server = newServer
        Task { [weak self, newServer] in
            do {
                let bound = try await newServer.start()
                await MainActor.run {
                    guard let self, self.server === newServer else { return }
                    self.running = true
                    self.port = bound
                    self.log.log("channels: mirror listening on port \(bound, privacy: .public)")
                }
            } catch {
                await MainActor.run {
                    guard let self else { return }
                    if self.server === newServer {
                        self.server = nil
                        self.running = false
                        self.port = nil
                    }
                    self.log.error("channels: mirror listener failed")
                }
            }
        }
    }

    private func stopServer() {
        guard let current = server else {
            running = false
            port = nil
            return
        }
        server = nil
        running = false
        port = nil
        current.stop()
        windowBytes = 0
        windowStartedMs = 0
    }

    private func recordServed(bytes: Int64) {
        fragmentsServed += 1
        bytesServed += bytes
        let now = PopopxChannelsStore.nowMs()
        if windowStartedMs == 0 { windowStartedMs = now }
        store.addRelayed(bytes: bytes, seconds: 0)
        windowBytes += bytes
        guard windowBytes >= PopopxTipsWire.minimumTicketBytes else { return }
        let elapsedSeconds = max(1, (now - windowStartedMs) / 1_000)
        guard let ticket = PopopxTipsWire.relayTicket(bytes: windowBytes, seconds: elapsedSeconds, endedAtMs: now) else {
            return
        }
        windowBytes = 0
        windowStartedMs = now
        let elapsed = elapsedSeconds
        Task { @MainActor in
            self.store.addRelayed(bytes: 0, seconds: elapsed)
            await PopopxChannelsInbox.shared.submitComputeTicket(ticket)
        }
    }
}

private extension PopopxChannelsStore {
    /// Store flag accessor kept internal to the service (does not create the state file read path
    /// on its own — `loadIfNeeded` is idempotent).
    func loadedEnabledFlag() -> Bool {
        loadIfNeeded()
        return computeTipEnabled
    }
}
