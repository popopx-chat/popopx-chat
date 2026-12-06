//
//  PopopxPersonalMemoryStoreTests.swift
//  POPOPX (iOS)
//
//  The properties the sealed shelf promises: layers recall only their own records, no plaintext
//  or scope name survives to disk, a wrong key fails closed instead of returning garbage, and
//  purge leaves neither files nor the Keychain key behind.
//

import CryptoKit
import XCTest
import PopopxMeshKit
@testable import POPOPX

final class PopopxPersonalMemoryStoreTests: XCTestCase {
    private var directory: URL!
    private var secrets: PopopxMemoryFakeSecrets!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-memory-tests-\(UUID().uuidString)", isDirectory: true)
        secrets = PopopxMemoryFakeSecrets()
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: directory)
    }

    private func makeStore(key: SymmetricKey? = SymmetricKey(size: .bits256)) -> PopopxPersonalMemoryStore {
        PopopxPersonalMemoryStore(directory: directory, secrets: secrets, key: key)
    }

    func testLayersRoundTripWithoutBleedingAndNewestFirst() throws {
        let store = makeStore()
        let t0 = Date(timeIntervalSince1970: 1_000)
        try store.remember("prefers tea", scope: .personal, now: t0)
        try store.remember("deadline friday", scope: .project("aurora"), now: t0.addingTimeInterval(1))
        try store.remember("birthday march", scope: .session(chatId: 7), now: t0.addingTimeInterval(2))
        try store.remember("likes oolong", scope: .personal, now: t0.addingTimeInterval(3))

        XCTAssertEqual(try store.recall(.personal), ["likes oolong", "prefers tea"])
        XCTAssertEqual(try store.recall(.project("aurora")), ["deadline friday"])
        XCTAssertEqual(try store.recall(.session(chatId: 7)), ["birthday march"])
        XCTAssertEqual(try store.recall(.session(chatId: 8)), [])
        XCTAssertEqual(try store.recall(.project("other")), [])
    }

    func testDiskBytesCarryNeitherPlaintextNorScopeNames() throws {
        let store = makeStore()
        try store.remember("marker-ZQ7-andromeda", scope: .project("project-vega"))
        let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        XCTAssertEqual(files.count, 1)
        let bytes = try Data(contentsOf: files[0])
        XCTAssertNil(bytes.range(of: Data("marker-ZQ7-andromeda".utf8)))
        XCTAssertNil(bytes.range(of: Data("project-vega".utf8)))
        XCTAssertNil(bytes.range(of: Data("scope".utf8)))
        // The filename is opaque too: it must not spell out the scope it belongs to.
        XCTAssertFalse(files[0].lastPathComponent.contains("vega"))
    }

    func testWrongKeyFailsClosed() throws {
        let writer = makeStore()
        try writer.remember("secret", scope: .personal)
        let stranger = makeStore(key: SymmetricKey(size: .bits256))
        XCTAssertThrowsError(try stranger.recall(.personal))
        XCTAssertThrowsError(try stranger.forget(.personal))
    }

    func testForgetRemovesOnlyTheNamedLayer() throws {
        let store = makeStore()
        try store.remember("a", scope: .personal)
        try store.remember("b", scope: .session(chatId: 3))
        XCTAssertEqual(try store.forget(.personal), 1)
        XCTAssertEqual(try store.recall(.personal), [])
        XCTAssertEqual(try store.recall(.session(chatId: 3)), ["b"])
        XCTAssertEqual(try store.forget(.personal), 0)
    }

    func testPurgeErasesFilesAndTheKeychainKeyThenTheShelfWorksAgain() throws {
        let store = PopopxPersonalMemoryStore(directory: directory, secrets: secrets, key: nil)
        try store.remember("x", scope: .personal)
        XCTAssertEqual(secrets.itemCount, 1)

        let erased = try store.purge()
        XCTAssertEqual(erased.count, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
        XCTAssertEqual(secrets.itemCount, 0)
        XCTAssertEqual(secrets.removeAllServices, [PopopxPersonalMemoryStore.keychainService])

        // A fresh key is minted on the next write, and the surviving epoch's records read back.
        try store.remember("y", scope: .personal)
        XCTAssertEqual(try store.recall(.personal), ["y"])
        XCTAssertEqual(secrets.itemCount, 1)
    }

    func testPurgeIsIdempotentOnAnEmptyShelf() throws {
        let store = makeStore()
        XCTAssertEqual(try store.purge(), [])
        XCTAssertEqual(try store.purge(), [])
    }
}

// MARK: - Fake Keychain

/// The `PopopxMeshSecretStoring` seam, in memory. The real Keychain is never touched by these
/// tests; the store's own `key:` injection covers the read path, and this fake covers the
/// mint-store-removeAll path that purge has to exercise.
private final class PopopxMemoryFakeSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [String: [String: Data]] = [:]
    private var removedAll: [String] = []

    func data(service: String, account: String) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return storage[service]?[account]
    }

    func set(_ data: Data, service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        storage[service, default: [:]][account] = data
    }

    func remove(service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        storage[service]?[account] = nil
    }

    func removeAll(service: String) throws {
        lock.lock()
        defer { lock.unlock() }
        storage[service] = nil
        removedAll.append(service)
    }

    var itemCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return storage.values.reduce(0) { $0 + $1.count }
    }

    var removeAllServices: [String] {
        lock.lock()
        defer { lock.unlock() }
        return removedAll
    }
}
