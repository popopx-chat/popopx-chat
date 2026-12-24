import CryptoKit
import XCTest
@testable import POPOPX

/// Pins the "user-triggered only" health contract: no background collection symbols anywhere in
/// the app sources, no background-delivery entitlement, a read-only usage string, a route that
/// matches exactly `popopx://health/sync` (and is classified as such, never as an invalid code),
/// and a service that seals exactly what its reader returned once.
final class PopopxHealthPrivacyTests: XCTestCase {

    /// apps/ios/POPOPX Snapshots/<this file> → repository root.
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // POPOPX Snapshots
        .deletingLastPathComponent() // ios
        .deletingLastPathComponent() // apps
        .deletingLastPathComponent() // repo root

    private static let appSourceRoots = ["apps/ios/Shared", "apps/ios/POPOPX NSE", "apps/ios/POPOPX SE"]

    /// 2027-01-15T08:00:00Z — the same instant the brief/PECS fixtures pin.
    private let fixedNow = Date(timeIntervalSince1970: 1_800_000_000)

    private let key = SymmetricKey(size: .bits256)
    private var directory: URL!
    private var store: PopopxPersonalMemoryStore!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-health-privacy-\(UUID().uuidString)", isDirectory: true)
        store = PopopxPersonalMemoryStore(directory: directory, key: key)
    }

    override func tearDownWithError() throws {
        if let directory {
            try? FileManager.default.removeItem(at: directory)
        }
    }

    private func makeCenter() -> PopopxHealthBriefCenter {
        let date = fixedNow
        return PopopxHealthBriefCenter(store: store, narrator: nil, now: { date })
    }

    // MARK: - Zero-collection source tripwire

    /// Symbols that would schedule, observe or deliver health reads outside a user action.
    private let bannedBackgroundHealthSymbols = [
        "enableBackgroundDelivery",
        "HKObserverQuery",
        "HKAnchoredObjectQuery",
        "HKBackgroundDeliveryFrequency",
        "HKUpdateFrequency",
    ]

    func testNoBackgroundHealthCollectionSymbolsInSources() throws {
        let files = try Self.swiftFiles()
        XCTAssertGreaterThan(files.count, 100, "the source scan must actually enumerate the app")
        var scannedHealthKitFiles = 0
        for file in files {
            let source = try String(contentsOf: file, encoding: .utf8)
            let code = Self.strippingComments(source)
            for symbol in bannedBackgroundHealthSymbols where code.contains(symbol) {
                XCTFail("\(Self.relative(file)) contains \(symbol); health reads must stay user-triggered")
            }
            if code.contains("HealthKit") {
                scannedHealthKitFiles += 1
                XCTAssertFalse(
                    code.contains("BGAppRefreshTask"),
                    "\(Self.relative(file)) mixes HealthKit with background refresh tasks"
                )
            }
        }
        XCTAssertGreaterThan(scannedHealthKitFiles, 0, "the scan must reach the HealthKit sources")
    }

    /// Control for the instrument itself: prose must not trip the scan, real calls and string
    /// literals must remain visible after stripping.
    func testCommentStrippingKeepsCodeAndDropsProse() {
        let prose = "// enableBackgroundDelivery must never appear\nlet value = 1 /* HKObserverQuery */\n"
        let stripped = Self.strippingComments(prose)
        XCTAssertFalse(stripped.contains("enableBackgroundDelivery"))
        XCTAssertFalse(stripped.contains("HKObserverQuery"))
        XCTAssertTrue(stripped.contains("let value = 1"))

        let real = Self.strippingComments("store.enableBackgroundDelivery(for: type) // tail comment\n")
        XCTAssertTrue(real.contains("enableBackgroundDelivery"), "a real call must survive stripping")

        let literal = Self.strippingComments("let marker = \"HKObserverQuery\"\n")
        XCTAssertTrue(literal.contains("HKObserverQuery"), "a string literal is code, not prose")
    }

    func testHealthKitEntitlementHasNoBackgroundDeliveryAccess() throws {
        let names = ["apps/ios/POPOPX (iOS).entitlements", "apps/ios/POPOPX (iOS) Release.entitlements"]
        for name in names {
            let url = Self.repoRoot.appendingPathComponent(name)
            let plist = try Self.propertyList(at: url)
            XCTAssertEqual(plist["com.apple.developer.healthkit"] as? Bool, true, "\(name): HealthKit entitlement missing")
            XCTAssertNil(
                plist["com.apple.developer.healthkit.access"],
                "\(name): background-delivery access must never be requested"
            )
        }
    }

    func testUsageStringsDescribeAReadOnlyUserTriggeredAccess() throws {
        let plist = try Self.propertyList(at: Self.repoRoot.appendingPathComponent("apps/ios/POPOPX--iOS--Info.plist"))
        let share = try XCTUnwrap(plist["NSHealthShareUsageDescription"] as? String)
        XCTAssertFalse(share.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        // App Store validation requires the update key whenever HealthKit's
        // requestAuthorization(toShare:read:) is linked, even with an empty toShare set. The copy
        // must keep the read-only contract explicit so the key cannot be read as write capability.
        let update = try XCTUnwrap(plist["NSHealthUpdateUsageDescription"] as? String)
        let trimmed = update.trimmingCharacters(in: .whitespacesAndNewlines)
        XCTAssertFalse(trimmed.isEmpty)
        XCTAssertTrue(trimmed.localizedCaseInsensitiveContains("does not write"), "the update string must state that POPOPX never writes health data")
        XCTAssertTrue(trimmed.localizedCaseInsensitiveContains("read-only"), "the update string must describe the user-triggered read-only access")
    }

    // MARK: - Route and classifier

    func testHealthSyncRouteMatchesOnlyItsExactShape() {
        XCTAssertEqual(PopopxHealthSyncRoute.link, "popopx://health/sync")
        XCTAssertTrue(PopopxHealthSyncRoute.matches(URL(string: "popopx://health/sync")!))
        XCTAssertTrue(PopopxHealthSyncRoute.matches(URL(string: "popopx://health/sync")!))
        // Scheme and host are case-insensitive per RFC 3986; the path is matched literally.
        XCTAssertTrue(PopopxHealthSyncRoute.matches(URL(string: "POPOPX://Health/sync")!))
        XCTAssertTrue(PopopxHealthSyncRoute.matches("  popopx://health/sync\n"))

        let rejected = [
            "https://health/sync",
            "popopx://health",
            "popopx://health/",
            "popopx://health/sync/",
            "popopx://health/Sync",
            "popopx://health/sync?steps=1",
            "popopx://health/sync#fragment",
            "popopx://health-brief?steps=1",
            "popopx://health//sync",
            "not a url at all",
        ]
        for text in rejected {
            if let url = URL(string: text.trimmingCharacters(in: .whitespacesAndNewlines)) {
                XCTAssertFalse(PopopxHealthSyncRoute.matches(url), "should reject URL: \(text)")
            }
            XCTAssertFalse(PopopxHealthSyncRoute.matches(text), "should reject text: \(text)")
        }
    }

    func testScanRouterClassifiesHealthSyncInsteadOfAnInvalidCode() {
        let link = "popopx://health/sync"
        XCTAssertEqual(PopopxScanRouter.classify(link), .healthSync(link))
        XCTAssertEqual(PopopxScanRouter.classify("  \(link)\n"), .healthSync(link))
        XCTAssertNotEqual(PopopxScanRouter.classify(link), .unknown)

        // A near-miss must not borrow the health flow.
        if case .healthSync = PopopxScanRouter.classify("popopx://health/sync?steps=1") {
            XCTFail("a health link with a query is not the one-shot trigger shape")
        }
    }

    func testSyncIntentStaysOutOfTheForeground() {
        XCTAssertFalse(SyncHealthDataIntent.openAppWhenRun)
    }

    // MARK: - One read, sealed once

    private struct StubReader: PopopxHealthSampleReading {
        enum Outcome: Sendable {
            case input(PopopxHealthBriefInput)
            case failure(PopopxHealthSyncError)
            case unknownFailure
        }

        let outcome: Outcome

        func readOnce(now: Date) async throws -> PopopxHealthBriefInput {
            switch outcome {
            case let .input(input): return input
            case let .failure(error): throw error
            case .unknownFailure: throw URLError(.timedOut)
            }
        }
    }

    private func makeService(_ outcome: StubReader.Outcome, center: PopopxHealthBriefCenter? = nil) -> PopopxHealthSyncService {
        PopopxHealthSyncService(center: center ?? makeCenter(), reader: StubReader(outcome: outcome))
    }

    func testServiceSealsTheSingleReadLocally() async throws {
        let center = makeCenter()
        let service = makeService(.input(PopopxHealthBriefInput(steps: 3_210, restingHeartRate: 57, sleepMinutes: 402)), center: center)

        let brief = try await service.runOnce(now: fixedNow)
        XCTAssertEqual(brief.steps, 3_210)
        XCTAssertEqual(brief.restingHeartRate, 57)
        XCTAssertEqual(brief.sleepMinutes, 402)
        XCTAssertFalse(brief.dialog.isEmpty)

        // The read produced exactly one sealed record, and nothing left the phone: the raw file
        // is ciphertext that cannot contain the metrics.
        XCTAssertEqual(try center.history(), [brief])
        let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        XCTAssertEqual(files.count, 1)
        let raw = try Data(contentsOf: files[0])
        let rawString = String(decoding: raw, as: UTF8.self)
        XCTAssertFalse(rawString.contains("3210"))
    }

    func testServiceMapsEveryFailureToItsDialog() async {
        await XCTAssertThrowsHealthSyncError(
            from: makeService(.failure(.unauthorized)),
            expected: .unauthorized
        )
        await XCTAssertThrowsHealthSyncError(
            from: makeService(.failure(.unavailable)),
            expected: .unavailable
        )
        await XCTAssertThrowsHealthSyncError(
            from: makeService(.unknownFailure),
            expected: .readFailed
        )
        // Reader succeeded but every value was unusable: the center refuses, the service says so.
        await XCTAssertThrowsHealthSyncError(
            from: makeService(.input(PopopxHealthBriefInput())),
            expected: .noReadings
        )
    }

    private func XCTAssertThrowsHealthSyncError(
        from service: PopopxHealthSyncService,
        expected: PopopxHealthSyncError,
        file: StaticString = #filePath,
        line: UInt = #line
    ) async {
        do {
            _ = try await service.runOnce(now: fixedNow)
            XCTFail("expected \(expected)", file: file, line: line)
        } catch {
            XCTAssertEqual(error as? PopopxHealthSyncError, expected, file: file, line: line)
        }
    }

    @MainActor
    func testLinkRouterConsumesOnlyItsOwnURLAndReportsTheDialog() async throws {
        let center = makeCenter()
        let service = makeService(.input(PopopxHealthBriefInput(steps: 42)), center: center)
        let router = PopopxHealthSyncLinkRouter(service: service)
        var presented: [String] = []

        XCTAssertFalse(router.handleURLOpen(URL(string: "popopx://health-brief?steps=1")!) { presented.append($0) })
        XCTAssertFalse(router.handleURLOpen(URL(string: "popopx://health/sync?steps=1")!) { presented.append($0) })
        XCTAssertTrue(presented.isEmpty)
        XCTAssertTrue(try center.history().isEmpty)

        XCTAssertTrue(router.handleURLOpen(URL(string: "popopx://health/sync")!) { presented.append($0) })
        let deadline = Date().addingTimeInterval(5)
        while presented.isEmpty, Date() < deadline {
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        XCTAssertEqual(presented.count, 1, "the matched link must report exactly one dialog")
        XCTAssertEqual(try center.history().count, 1)
    }

    // MARK: - Source scanning

    private static func swiftFiles() throws -> [URL] {
        var result: [URL] = []
        for root in appSourceRoots {
            let base = repoRoot.appendingPathComponent(root)
            let enumerator = FileManager.default.enumerator(at: base, includingPropertiesForKeys: nil)
            while let url = enumerator?.nextObject() as? URL {
                if url.pathExtension == "swift" {
                    result.append(url)
                }
            }
        }
        return result
    }

    private static func relative(_ url: URL) -> String {
        url.path.replacingOccurrences(of: repoRoot.path + "/", with: "")
    }

    private static func propertyList(at url: URL) throws -> [String: Any] {
        let data = try Data(contentsOf: url)
        let plist = try PropertyListSerialization.propertyList(from: data, format: nil)
        return try XCTUnwrap(plist as? [String: Any], "cannot parse plist at \(url.lastPathComponent)")
    }

    /// Removes `//` and `/* */` comments (string literals are kept) so a rule described in prose
    /// never trips the absence assertions, while real calls remain visible.
    static func strippingComments(_ source: String) -> String {
        var output = String()
        output.reserveCapacity(source.count)
        var index = source.startIndex
        var inBlock = false
        var inLine = false
        var inString = false
        var escaped = false
        while index < source.endIndex {
            let char = source[index]
            let nextIndex = source.index(after: index)
            let next: Character? = nextIndex < source.endIndex ? source[nextIndex] : nil
            if inLine {
                if char == "\n" {
                    inLine = false
                    output.append(char)
                }
            } else if inBlock {
                if char == "*", next == "/" {
                    inBlock = false
                    index = nextIndex
                } else if char == "\n" {
                    output.append(char)
                }
            } else if inString {
                output.append(char)
                if escaped {
                    escaped = false
                } else if char == "\\" {
                    escaped = true
                } else if char == "\"" {
                    inString = false
                }
            } else if char == "/", next == "/" {
                inLine = true
                index = nextIndex
            } else if char == "/", next == "*" {
                inBlock = true
                index = nextIndex
            } else {
                output.append(char)
                if char == "\"" {
                    inString = true
                }
            }
            index = source.index(after: index)
        }
        return output
    }
}
