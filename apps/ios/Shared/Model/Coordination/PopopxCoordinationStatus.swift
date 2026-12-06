//
//  PopopxCoordinationStatus.swift
//  POPOPX
//
//  One vocabulary for "where is this piece of work" across the lanes that currently answer in
//  their own words: the node wire says delivered/queued/notDelivered, the mesh router says
//  which path it is on, and the device-sync manager only has a running flag. Adapters live
//  here; no view switches on this type yet — adoption is by the lanes themselves and by the AI
//  runtime's task events, which use the same cases.
//

import Foundation
import PopopxMeshKit

enum PopopxCoordinationStatus: Hashable, Sendable {
    /// Nothing pending in this lane.
    case idle
    /// Accepted, waiting for a transport window.
    case queued
    /// On the wire right now.
    case inFlight
    case delivered
    case failed(reason: String)
    /// The deadline passed without an answer; distinct from a refusal.
    case expired
}

// MARK: - Adapters

extension PopopxCoordinationStatus {
    /// The node wire's three honest answers (`PopopxSilentSignalingRouter.swift:118`).
    init(nodeDelivery delivery: PopopxNodeDelivery) {
        switch delivery {
        case .delivered: self = .delivered
        case .queued: self = .queued
        case .notDelivered: self = .failed(reason: "refused, errored or past the delivery deadline")
        }
    }

    /// The mesh router's path state (`PopopxMessageRouter.swift:265`), read as work state:
    /// anything waiting in the backlog is `queued`, active mesh paths are `inFlight`, and a
    /// stranger with no exchanged card is the one honest failure.
    init(meshRouting status: PopopxRoutingStatus) {
        switch status {
        case .smpOnline: self = .idle
        case .pathUnknown: self = .idle
        case .meshOnly: self = .inFlight
        case .dualChannel: self = .inFlight
        case .queued: self = .queued
        case .unboundStranger: self = .failed(reason: "no public card exchanged yet")
        }
    }

    /// The device-sync manager's running flag; a link without a live loop is `idle` on this
    /// device even though the desktop may still hold its side.
    static func deviceSync(running: Bool) -> PopopxCoordinationStatus {
        running ? .inFlight : .idle
    }
}
