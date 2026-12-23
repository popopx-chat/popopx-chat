//
//  PopopxDatabaseOpenRetryTests.swift
//  POPOPX Snapshot
//
//  Pins the cold-start database-open retry (field report 2026-12-11): a transient
//  `ErrorCan'tOpen` recovers on the retry with the 150/300/600 ms backoff, the budget is exactly
//  three retries and the real error still surfaces when they run out, and identity or SQL
//  failures are never retried.
//

import XCTest
import POPOPXChat
@testable import POPOPX

final class PopopxDatabaseOpenRetryTests: XCTestCase {
    private let transient = DBMigrationResult.errorSQL(
        dbFile: "popopx_v1_chat.db",
        migrationSQLError: "SQLite3 returned ErrorCan'tOpen while attempting to perform open: popopx_v1_chat.db: unable to open database file"
    )

    func testTransientOpenFailureRecoversOnTheSecondAttempt() {
        var attempts = 0
        var resets = 0
        var sleeps: [UInt64] = []
        var probes = 0
        let result = PopopxDatabaseOpenRetry.open(
            migrate: {
                attempts += 1
                return attempts == 1 ? (true, self.transient) : (true, .ok)
            },
            reset: { resets += 1 },
            protectedDataAvailable: { probes += 1; return true },
            sleepMs: { sleeps.append($0) }
        )
        XCTAssertEqual(result.1, .ok, "the retry recovers smoothly into the main UI")
        XCTAssertEqual(attempts, 2)
        XCTAssertEqual(resets, 1, "the cached migration result is cleared before the retry")
        XCTAssertEqual(sleeps, [150], "the first backoff is 150 ms")
        XCTAssertEqual(probes, 1, "each retry consults the file-protection probe")
    }

    func testThreeFailuresExhaustTheBackoffAndKeepTheError() {
        var attempts = 0
        var sleeps: [UInt64] = []
        let result = PopopxDatabaseOpenRetry.open(
            migrate: { attempts += 1; return (true, self.transient) },
            reset: {},
            protectedDataAvailable: { false },
            sleepMs: { sleeps.append($0) }
        )
        XCTAssertEqual(attempts, 4, "the initial attempt plus exactly three retries")
        XCTAssertEqual(sleeps, [150, 300, 600])
        XCTAssertEqual(result.1, self.transient, "the caller still sees the real error")
    }

    func testWrongPassphraseIsNeverRetried() {
        var attempts = 0
        let result = PopopxDatabaseOpenRetry.open(
            migrate: { attempts += 1; return (true, .errorNotADatabase(dbFile: "popopx_v1_chat.db")) },
            reset: {},
            protectedDataAvailable: { true },
            sleepMs: { _ in XCTFail("no backoff for an identity error") }
        )
        XCTAssertEqual(attempts, 1)
        XCTAssertEqual(result.1, .errorNotADatabase(dbFile: "popopx_v1_chat.db"))
    }

    func testNonTransientSqlFailuresAreNotRetried() {
        var attempts = 0
        let migrationError = DBMigrationResult.errorSQL(dbFile: "popopx_v1_chat.db", migrationSQLError: "no such table: users")
        let result = PopopxDatabaseOpenRetry.open(
            migrate: { attempts += 1; return (true, migrationError) },
            reset: {},
            protectedDataAvailable: { true },
            sleepMs: { _ in XCTFail("a migration failure must surface immediately") }
        )
        XCTAssertEqual(attempts, 1)
        XCTAssertEqual(result.1, migrationError)
    }

    func testUnknownJsonCarryingNotADatabaseIsNotRetried() {
        let json = #"{"type":"errorNotADatabase","dbFile":"popopx_v1_chat.db"}"#
        var attempts = 0
        _ = PopopxDatabaseOpenRetry.open(
            migrate: { attempts += 1; return (true, .unknown(json: json)) },
            reset: {},
            protectedDataAvailable: { true },
            sleepMs: { _ in XCTFail("an identity error inside an unknown envelope is still an identity error") }
        )
        XCTAssertEqual(attempts, 1)
    }

    func testUnknownJsonCarryingCantOpenRetries() {
        var attempts = 0
        var sleeps: [UInt64] = []
        let result = PopopxDatabaseOpenRetry.open(
            migrate: {
                attempts += 1
                return attempts == 1
                    ? (true, .unknown(json: "SQLite3 returned ErrorCan'tOpen: unable to open database file"))
                    : (true, .ok)
            },
            reset: {},
            protectedDataAvailable: { true },
            sleepMs: { sleeps.append($0) }
        )
        XCTAssertEqual(result.1, .ok)
        XCTAssertEqual(attempts, 2)
        XCTAssertEqual(sleeps, [150])
    }
}

final class PopopxArchiveFileAccessTests: XCTestCase {
    func testNonScopedArchiveIsImportedWithoutCallingEnd() {
        var began: [URL] = []
        var ended: [URL] = []
        var readable: [URL] = []
        let url = URL(fileURLWithPath: "/tmp/exported/popopx-chat.zip")
        let access = PopopxArchiveFileAccess(
            begin: { began.append($0); return false },
            end: { ended.append($0) },
            isReadable: { readable.append($0); return true }
        )
        var bodyRan = false
        let readableResult = access.withAccess(to: url) { target in
            bodyRan = true
            XCTAssertEqual(target, url)
            return access.isReadable(target)
        }
        XCTAssertTrue(bodyRan, "a URL without a security scope is still accessed")
        XCTAssertTrue(readableResult)
        XCTAssertEqual(began, [url])
        XCTAssertTrue(ended.isEmpty, "a scope that never opened is never closed")
        XCTAssertEqual(readable, [url])
    }

    func testScopedArchiveIsClosedAfterTheBodyAndOnThrow() {
        var events: [String] = []
        let url = URL(fileURLWithPath: "/tmp/picked/database.zip")
        let access = PopopxArchiveFileAccess(
            begin: { _ in events.append("begin"); return true },
            end: { _ in events.append("end") },
            isReadable: { _ in true }
        )
        struct Boom: Error {}
        do {
            try access.withAccess(to: url) { _ in
                events.append("body")
                throw Boom()
            }
            XCTFail("the body error must be rethrown")
        } catch is Boom {
        } catch {
            XCTFail("unexpected error \(error)")
        }
        XCTAssertEqual(events, ["begin", "body", "end"])
    }

    func testUnreadableArchiveIsDetectedIndependentlyOfTheScopeResult() {
        let url = URL(fileURLWithPath: "/tmp/missing/database.zip")
        var ended = 0
        let access = PopopxArchiveFileAccess(
            begin: { _ in false },
            end: { _ in ended += 1 },
            isReadable: { _ in false }
        )
        let scoped = access.begin(url)
        defer {
            if scoped { access.end(url) }
        }
        XCTAssertFalse(access.isReadable(url), "the readability probe decides, not the scope result")
        XCTAssertEqual(ended, 0)
    }
}
