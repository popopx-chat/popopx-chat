//
//  PopopxHealthSync.swift
//  POPOPX (iOS)
//
//  The one health read the app is allowed to perform, and the two ways the user asks for it:
//  the "Sync Health Data to POPOPX" App Intent (runs from the user's own Shortcut, never on a
//  schedule the app controls) and the `popopx://health/sync` link (the Shortcut's "Open URL"
//  action). Both perform exactly one foreground read of steps, resting heart rate and sleep and
//  hand the numbers to `PopopxHealthBriefCenter`, which seals the brief with AES-256-GCM on this
//  phone. There is no background delivery, no observer query, no scheduled refresh — the guard
//  test `PopopxHealthPrivacyTests` fails the build if such a call ever appears in the sources.
//

import AppIntents
import Foundation
import HealthKit
import SwiftUI

// MARK: - Route

/// `popopx://health/sync` — the only link that triggers the one-shot read.
///
/// Strict on shape (exact host, exact path, no query, no fragment) so a half-typed link falls
/// into the app's generic invalid-URL alert instead of silently reading health data.
enum PopopxHealthSyncRoute {
    static let link = "popopx://health/sync"

    static func matches(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "popopx",
              url.host?.lowercased() == "health",
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        else { return false }
        return components.path == "/sync" && components.query == nil && components.fragment == nil
    }

    static func matches(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed) else { return false }
        return matches(url)
    }
}

// MARK: - Errors

/// Everything the sync can fail with, each mapped to one user-facing dialog. The dialogs stay
/// generic on purpose: no health value ever appears in an error path.
enum PopopxHealthSyncError: Error, Equatable {
    case unavailable
    case unauthorized
    case noReadings
    case readFailed

    var message: String {
        switch self {
        case .unavailable:
            return String(localized: "Health data is not available on this device.")
        case .unauthorized:
            return String(localized: "Health access is off. Allow POPOPX in the Health app, then run the action again.")
        case .noReadings:
            return String(localized: "No recent health readings were found on this device.")
        case .readFailed:
            return String(localized: "The health read did not finish. Try again.")
        }
    }
}

// MARK: - Sample reader

/// The seam the tests stub. The real implementation is `PopopxHealthKitReader`; nothing else in
/// the app talks to the Health database.
protocol PopopxHealthSampleReading: Sendable {
    func readOnce(now: Date) async throws -> PopopxHealthBriefInput
}

/// One-shot reads of today's steps, the latest resting heart rate and last night's sleep.
///
/// Every call here is attached to a single user action and finishes immediately — nothing is
/// scheduled, observed or delivered later.
struct PopopxHealthKitReader: PopopxHealthSampleReading {
    func readOnce(now: Date = Date()) async throws -> PopopxHealthBriefInput {
        guard HKHealthStore.isHealthDataAvailable() else { throw PopopxHealthSyncError.unavailable }
        let store = HKHealthStore()
        let readTypes: Set<HKObjectType> = [
            HKQuantityType(.stepCount),
            HKQuantityType(.restingHeartRate),
            HKCategoryType(.sleepAnalysis),
        ]
        let granted = try await Self.requestAuthorization(store: store, readTypes: readTypes)
        guard granted else { throw PopopxHealthSyncError.unauthorized }

        async let steps = Self.readSteps(store: store, now: now)
        async let heartRate = Self.readRestingHeartRate(store: store, now: now)
        async let sleep = Self.readSleepMinutes(store: store, now: now)
        let input = PopopxHealthBriefInput(
            steps: try await steps,
            restingHeartRate: try await heartRate,
            sleepMinutes: try await sleep
        )
        guard input.steps != nil || input.restingHeartRate != nil || input.sleepMinutes != nil else {
            throw PopopxHealthSyncError.noReadings
        }
        return input
    }

    // MARK: Queries

    private static func requestAuthorization(store: HKHealthStore, readTypes: Set<HKObjectType>) async throws -> Bool {
        try await withCheckedThrowingContinuation { continuation in
            store.requestAuthorization(toShare: [], read: readTypes) { success, error in
                if let error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume(returning: success)
                }
            }
        }
    }

    /// Today's step total (cumulative sum from the start of the local day).
    static func readSteps(store: HKHealthStore, now: Date) async throws -> Int? {
        let start = Calendar.current.startOfDay(for: now)
        let predicate = HKQuery.predicateForSamples(withStart: start, end: now, options: .strictStartDate)
        let statistics: HKStatistics? = try await withCheckedThrowingContinuation { continuation in
            let query = HKStatisticsQuery(
                quantityType: HKQuantityType(.stepCount),
                quantitySamplePredicate: predicate,
                options: .cumulativeSum
            ) { _, stats, error in
                if let error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume(returning: stats)
                }
            }
            store.execute(query)
        }
        guard let sum = statistics?.sumQuantity()?.doubleValue(for: .count()) else { return nil }
        return Int(sum.rounded())
    }

    /// The most recent resting heart rate from the last 48 hours.
    static func readRestingHeartRate(store: HKHealthStore, now: Date) async throws -> Int? {
        let start = now.addingTimeInterval(-48 * 3_600)
        let predicate = HKQuery.predicateForSamples(withStart: start, end: now, options: .strictStartDate)
        let samples: [HKQuantitySample]? = try await withCheckedThrowingContinuation { continuation in
            let query = HKSampleQuery(
                sampleType: HKQuantityType(.restingHeartRate),
                predicate: predicate,
                limit: 1,
                sortDescriptors: [NSSortDescriptor(key: HKSampleSortIdentifierEndDate, ascending: false)]
            ) { _, samples, error in
                if let error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume(returning: samples as? [HKQuantitySample])
                }
            }
            store.execute(query)
        }
        guard let latest = samples?.first else { return nil }
        let unit = HKUnit.count().unitDivided(by: .minute())
        return Int(latest.quantity.doubleValue(for: unit).rounded())
    }

    /// Sleep minutes accumulated in the last 24 hours, counting only asleep stages.
    static func readSleepMinutes(store: HKHealthStore, now: Date) async throws -> Int? {
        let start = now.addingTimeInterval(-24 * 3_600)
        let predicate = HKQuery.predicateForSamples(withStart: start, end: now, options: .strictEndDate)
        let samples: [HKCategorySample]? = try await withCheckedThrowingContinuation { continuation in
            let query = HKSampleQuery(
                sampleType: HKCategoryType(.sleepAnalysis),
                predicate: predicate,
                limit: HKObjectQueryNoLimit,
                sortDescriptors: nil
            ) { _, samples, error in
                if let error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume(returning: samples as? [HKCategorySample])
                }
            }
            store.execute(query)
        }
        let asleep = (samples ?? []).filter { isAsleep($0.value) }
        guard !asleep.isEmpty else { return nil }
        let seconds = asleep.reduce(0.0) { $0 + $1.endDate.timeIntervalSince($1.startDate) }
        return Int((seconds / 60).rounded())
    }

    static func isAsleep(_ value: Int) -> Bool {
        if #available(iOS 16.0, *) {
            return value == HKCategoryValueSleepAnalysis.asleepUnspecified.rawValue
                || value == HKCategoryValueSleepAnalysis.asleepCore.rawValue
                || value == HKCategoryValueSleepAnalysis.asleepDeep.rawValue
                || value == HKCategoryValueSleepAnalysis.asleepREM.rawValue
        }
        return value == HKCategoryValueSleepAnalysis.asleep.rawValue
    }
}

// MARK: - Service

/// The single entry point both triggers share: read once, seal once.
///
/// The service owns no timer, no queue and no schedule — an instance exists, performs the read
/// the caller just asked for, and goes quiet again.
final class PopopxHealthSyncService: Sendable {
    static let shared = PopopxHealthSyncService()

    let center: PopopxHealthBriefCenter
    let reader: any PopopxHealthSampleReading

    init(
        center: PopopxHealthBriefCenter = .shared,
        reader: any PopopxHealthSampleReading = PopopxHealthKitReader()
    ) {
        self.center = center
        self.reader = reader
    }

    func runOnce(now: Date = Date()) async throws -> PopopxHealthBrief {
        let input: PopopxHealthBriefInput
        do {
            input = try await reader.readOnce(now: now)
        } catch let error as PopopxHealthSyncError {
            throw error
        } catch {
            throw PopopxHealthSyncError.readFailed
        }
        do {
            return try await center.generate(input)
        } catch PopopxHealthBriefError.noUsableValues {
            throw PopopxHealthSyncError.noReadings
        }
    }
}

// MARK: - App Intent

/// The Shortcuts action: "Sync Health Data to POPOPX". Runs only when the user's own automation
/// (or a manual tap in Shortcuts) invokes it; `openAppWhenRun` stays false so the action never
/// pulls the app to the foreground.
struct SyncHealthDataIntent: AppIntent {
    static let title: LocalizedStringResource = "Sync Health Data to POPOPX"

    static let description = IntentDescription(
        "Reads steps, resting heart rate and sleep once — only when you run this action — and seals a morning brief on this phone. Nothing is read in the background."
    )

    static let openAppWhenRun = false

    init() {}

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        do {
            let brief = try await PopopxHealthSyncService.shared.runOnce()
            return .result(dialog: IntentDialog(stringLiteral: brief.dialog))
        } catch let error as PopopxHealthSyncError {
            return .result(dialog: IntentDialog(stringLiteral: error.message))
        } catch {
            return .result(dialog: IntentDialog(stringLiteral: String(
                localized: "The brief could not be sealed. Unlock the phone once and try again."
            )))
        }
    }
}

// MARK: - Link router

/// The `popopx://health/sync` funnel, registered in `ContentView` next to the other deep links.
/// A matched link starts the one-shot read; a malformed one is rejected here and falls through
/// to the app's generic invalid-URL alert on purpose.
@MainActor
final class PopopxHealthSyncLinkRouter {
    static let shared = PopopxHealthSyncLinkRouter()

    private let service: PopopxHealthSyncService

    init(service: PopopxHealthSyncService = .shared) {
        self.service = service
    }

    /// Returns true when the URL belonged to this feature (the read is now running).
    @discardableResult
    func handleURLOpen(_ url: URL, present: ((String) -> Void)? = nil) -> Bool {
        guard PopopxHealthSyncRoute.matches(url) else { return false }
        Task {
            do {
                let brief = try await service.runOnce()
                Self.present(message: brief.dialog, using: present)
            } catch let error as PopopxHealthSyncError {
                Self.present(message: error.message, using: present)
            } catch {
                Self.present(message: String(localized: "The health read did not finish. Try again."), using: present)
            }
        }
        return true
    }

    /// Sheet hosts pass a presenter that shows the dialog above their own content; the app-level
    /// funnel (a Shortcut's "Open URL" with no sheet on top) falls back to the shared alert.
    private static func present(message: String, using present: ((String) -> Void)?) {
        if let present {
            present(message)
        } else {
            AlertManager.shared.showAlert(Alert(
                title: Text("Apple Watch morning brief"),
                message: Text(message)
            ))
        }
    }
}
