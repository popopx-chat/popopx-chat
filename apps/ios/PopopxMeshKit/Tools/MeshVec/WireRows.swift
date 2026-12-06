//
//  WireRows.swift
//  MeshVec
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  fragment, gcs, config.
//
//  All three are regenerated from inputs: the fragment driver table and the payload formula are the
//  mint's inputs, the GCS ids/rate/probes are its inputs, and the config rows are read off the
//  library's `PopopxMeshConfig.default` field by field. Nothing here copies a frozen output.
//

import Foundation
@testable import PopopxMeshKit

enum WireRows {
    // MARK: - fragment

    private struct FragmentDriver {
        let payloadLength: Int
        let budget: Int
        let fragmentIDHex: String
    }

    // The tool's seven calls, in its own order (`main.swift:207-213` in the mint).
    private static let fragmentDrivers: [FragmentDriver] = [
        FragmentDriver(payloadLength: 1000, budget: 469, fragmentIDHex: "0102030405060708"),
        FragmentDriver(payloadLength: 100, budget: 469, fragmentIDHex: "0a0b0c0d0e0f1011"),
        FragmentDriver(payloadLength: 456, budget: 469, fragmentIDHex: "0a0b0c0d0e0f1011"),
        FragmentDriver(payloadLength: 457, budget: 469, fragmentIDHex: "0a0b0c0d0e0f1011"),
        FragmentDriver(payloadLength: 0, budget: 469, fragmentIDHex: "0a0b0c0d0e0f1011"),
        FragmentDriver(payloadLength: 100, budget: 13, fragmentIDHex: "0a0b0c0d0e0f1011"),
        FragmentDriver(payloadLength: 100, budget: 469, fragmentIDHex: "0a0b0c0d0e0f10"),
    ]

    /// The packet every driver case was built from: MESSAGE, ttl 7, fixed timestamp, no recipient.
    private static func source(_ payloadLength: Int) -> PopopxMeshPacket {
        PopopxMeshPacket(
            type: PopopxMeshMessageType.message.rawValue,
            ttl: 7,
            timestamp: 1_795_614_944_000,
            senderID: Data((0..<8).map { UInt8($0 + 1) }),
            recipientID: nil,
            payload: Data((0..<payloadLength).map { UInt8($0 % 251) })
        )
    }

    private static func parsedRow(_ header: PopopxMeshFragmentHeader) -> String {
        "key=\(header.key.sender)/\(header.key.id)"
            + " index=\(header.index) total=\(header.total)"
            + " type=\(header.originalType) dataLen=\(header.data.count)"
    }

    static func fragment() throws -> [(String, String)] {
        var rows: [(String, String)] = []
        for driver in fragmentDrivers {
            guard let fragmentID = dataFromHex(driver.fragmentIDHex) else {
                throw MeshVecFailure("fragment driver id \(driver.fragmentIDHex) is not hex")
            }
            guard let fragments = PopopxMeshFragmenter.fragment(
                source(driver.payloadLength),
                maxPayloadBytes: driver.budget,
                fragmentID: fragmentID
            ) else {
                rows.append(("fragment.nil", "payload=\(driver.payloadLength) budget=\(driver.budget)"))
                continue
            }
            rows.append(("fragment.count", String(fragments.count)))
            for (index, fragment) in fragments.enumerated() {
                guard let encoded = fragment.encoded(padded: false) else {
                    throw MeshVecFailure("fragment \(index) of payload \(driver.payloadLength) refused to encode")
                }
                guard let header = PopopxMeshFragmentHeader(packet: fragment) else {
                    throw MeshVecFailure("fragment \(index) of payload \(driver.payloadLength) has no header")
                }
                rows.append(("fragment.\(index).len", String(encoded.count)))
                // The freeze records the first 22 header bytes plus the whole 13-byte fragment header.
                rows.append(("fragment.\(index).head13", hexString(encoded.prefix(35))))
                rows.append(("fragment.\(index).parsed", parsedRow(header)))
            }
        }
        return rows
    }

    // MARK: - gcs

    static func gcs() throws -> [(String, String)] {
        let ids = (0..<64).map { Data("id-\($0)".utf8) }
        let maxBytes = 4096
        let rate = 1.0 / 4096.0
        var rows: [(String, String)] = []

        // The six rates are the mint's inputs; the label states the rate, the value is derived.
        for probeRate in [0.000_244_140_625, 0.000_976_562_5, 0.01, 1e-12, 0.5, 0.0] {
            rows.append(("gcs.deriveP(\(probeRate))", String(PopopxGCSFilter.deriveP(targetFalsePositiveRate: probeRate))))
        }

        guard let filter = PopopxGCSFilter.build(ids: ids, maxBytes: maxBytes, targetFalsePositiveRate: rate) else {
            throw MeshVecFailure("PopopxGCSFilter.build refused the 64 recorded ids")
        }
        rows.append(("gcs.p", String(filter.p)))
        rows.append(("gcs.m", String(filter.m)))
        rows.append(("gcs.included", String(filter.includedCount)))
        rows.append(("gcs.serialized", hexString(filter.serialized)))
        rows.append(("gcs.serializedLen", String(filter.serialized.count)))
        rows.append(("gcs.containsKnown", boolText(ids.allSatisfy { filter.contains($0) })))
        rows.append(("gcs.bucketFirst", String(filter.bucket(for: ids[0]))))
        rows.append(("gcs.bucketLast", String(filter.bucket(for: ids[ids.count - 1]))))
        guard let roundTrip = PopopxGCSFilter(data: filter.serialized) else {
            throw MeshVecFailure("PopopxGCSFilter refused its own serialization")
        }
        rows.append(("gcs.roundTrip", boolText(roundTrip == filter)))
        rows.append(("gcs.roundTripSerialized", hexString(roundTrip.serialized)))

        // The measured false-positive rate: 20,000 probes that are not in the set.
        var falsePositives = 0
        for index in 0..<20_000 {
            let probe = Data("probe-\(index)".utf8)
            if !ids.contains(probe), filter.contains(probe) { falsePositives += 1 }
        }
        rows.append(("gcs.falsePositiveRate", String(Double(falsePositives) / 20_000.0)))

        guard let empty = PopopxGCSFilter.build(ids: [], maxBytes: maxBytes, targetFalsePositiveRate: rate) else {
            throw MeshVecFailure("PopopxGCSFilter.build refused the empty set")
        }
        rows.append(("gcs.empty.serialized", hexString(empty.serialized)))
        rows.append(("gcs.empty.containsAny", boolText(empty.contains(Data("anything".utf8)))))
        guard let decodedEmpty = PopopxGCSFilter(data: empty.serialized) else {
            throw MeshVecFailure("PopopxGCSFilter refused the empty set's own serialization")
        }
        rows.append(("gcs.empty.decoded", String(decodedEmpty.includedCount)))
        return rows
    }

    // MARK: - config

    static func config() -> [(String, String)] {
        let config = PopopxMeshConfig.default
        return [
            ("config.ttlDefault", "\(config.ttlDefault)"),
            ("config.fragmentRelayTtlCap", "\(config.fragmentRelayTtlCap)"),
            ("config.highDegreeThreshold", "\(config.highDegreeThreshold)"),
            ("config.denseBroadcastTtlCap", "\(config.denseBroadcastTtlCap)"),
            ("config.fragmentSize", "\(config.fragmentSize)"),
            ("config.maxMTU", "\(config.maxMTU)"),
            ("config.fragmentLifetime", "\(config.fragmentLifetime)"),
            ("config.maxInFlightAssemblies", "\(config.maxInFlightAssemblies)"),
            ("config.maxReassembledBytes", "\(config.maxReassembledBytes)"),
            ("config.relayMinDelay", "\(config.relayMinDelay)"),
            ("config.relayMaxDelay", "\(config.relayMaxDelay)"),
            ("config.recentPacketWindow", "\(config.recentPacketWindow)"),
            ("config.recentPacketMaxCount", "\(config.recentPacketMaxCount)"),
            ("config.refusalPacketWindow", "\(config.refusalPacketWindow)"),
            ("config.refusalPacketMaxCount", "\(config.refusalPacketMaxCount)"),
            ("config.messageDedupMaxAge", "\(config.messageDedupMaxAge)"),
            ("config.messageDedupMaxCount", "\(config.messageDedupMaxCount)"),
            ("config.scanOnDuration", "\(config.scanOnDuration)"),
            ("config.scanOffDuration", "\(config.scanOffDuration)"),
            ("config.announceInterval", "\(config.announceInterval)"),
            ("config.connectTimeout", "\(config.connectTimeout)"),
            ("config.maxCentralLinks", "\(config.maxCentralLinks)"),
            ("config.maintenanceInterval", "\(config.maintenanceInterval)"),
            ("config.peerReachabilityTimeout", "\(config.peerReachabilityTimeout)"),
            ("config.bleAckTimeout", "\(config.bleAckTimeout)"),
            ("config.meshDeliveryRetries", "\(config.meshDeliveryRetries)"),
            ("config.smpAckTimeout", "\(config.smpAckTimeout)"),
            ("config.serviceUUID", config.serviceUUID),
            ("config.characteristicUUID", config.characteristicUUID),
            ("config.centralRestoreIdentifier", config.centralRestoreIdentifier),
            ("config.peripheralRestoreIdentifier", config.peripheralRestoreIdentifier),
            ("config.noiseTransportOverhead", "\(config.noiseTransportOverhead)"),
        ]
    }
}
