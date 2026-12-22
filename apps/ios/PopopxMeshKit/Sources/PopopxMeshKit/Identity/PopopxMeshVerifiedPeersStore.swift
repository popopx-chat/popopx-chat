//
//  PopopxMeshVerifiedPeersStore.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Peers whose mesh public key was verified face to face: module 8's proximity pairing hands both
//  sides' keys over the encrypted MultipeerConnectivity link before either side calls `/_connect`.
//  The health monitor's `allNodes()` only lists peers the radio currently hears, so a verified
//  friend who is out of radio range — or who lives on a device with no Bluetooth at all — would
//  drop out of `observedMeshPublicKeyHexes()` and with it out of every binding resolution that
//  reads that list. This ledger keeps those keys next to the other mesh cache files, so a proximity
//  pairing's key survives the radio being silent; the panic wipe clears `Documents/popopx_mesh/`.
//

import Foundation

public actor PopopxMeshVerifiedPeersStore {
    public static let fileName = "verified_peers.json"
    public static let schemaVersion = 1
    public static let defaultMaxEntries = 64

    public static let shared = PopopxMeshVerifiedPeersStore()

    private struct Stored: Codable {
        var schemaVersion: Int
        var peers: [String]
    }

    public nonisolated let fileURL: URL
    public nonisolated let maxEntries: Int

    private var loaded = false
    private var peers: [String] = []

    public init(
        fileURL: URL = PopopxMeshPaths.meshDirectory()
            .appendingPathComponent(PopopxMeshVerifiedPeersStore.fileName),
        maxEntries: Int = PopopxMeshVerifiedPeersStore.defaultMaxEntries
    ) {
        self.fileURL = fileURL
        self.maxEntries = max(1, maxEntries)
    }

    /// Records a key the pairing exchange verified. A malformed candidate is dropped rather than
    /// remembered in a second spelling; an already-recorded key moves to the tail so the cap trims
    /// the least recently verified entry first.
    public func record(meshPublicKeyHex candidate: String) {
        guard let canonical = IdentityMappingStore.canonicalMeshPublicKeyHex(candidate) else { return }
        loadIfNeeded()
        let wasLast = peers.last == canonical
        peers.removeAll { $0 == canonical }
        peers.append(canonical)
        if peers.count > maxEntries {
            peers.removeFirst(peers.count - maxEntries)
        }
        if !wasLast { persist() }
        PopopxMeshLog.pairing.notice(
            "🔐 verified peer mesh key recorded \(canonical.prefix(8), privacy: .public)"
        )
    }

    public func all() -> [String] {
        loadIfNeeded()
        return peers
    }

    public func contains(meshPublicKeyHex candidate: String) -> Bool {
        guard let canonical = IdentityMappingStore.canonicalMeshPublicKeyHex(candidate) else { return false }
        return all().contains(canonical)
    }

    public func clear() {
        loadIfNeeded()
        guard !peers.isEmpty else { return }
        peers = []
        persist()
    }

    private func loadIfNeeded() {
        guard !loaded else { return }
        loaded = true
        guard let data = try? Data(contentsOf: fileURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data)
        else {
            peers = []
            return
        }
        peers = stored.peers.compactMap { IdentityMappingStore.canonicalMeshPublicKeyHex($0) }
        if peers.count > maxEntries {
            peers.removeFirst(peers.count - maxEntries)
        }
    }

    private func persist() {
        let stored = Stored(schemaVersion: Self.schemaVersion, peers: peers)
        do {
            try PopopxMeshFileStore.write(stored, to: fileURL)
        } catch {
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            guard let data = try? encoder.encode(stored) else { return }
            try? FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try? data.write(to: fileURL, options: [.atomic])
        }
    }
}
