//
//  PopopxLocalAITests.swift
//  POPOPX Snapshots
//
//  Pins the local inference ladder's contracts: the router degrades Apple → MNN → rules and
//  never silently answers from a rung the user pinned below; the bundled catalog only verifies
//  under the pinned Ed25519 key; the model manager refuses a tampered catalog before touching
//  the network, fails closed on a bad size/digest and seals every weight byte under AES-256-GCM;
//  Panic Wipe erases the sealed shelf; and the MNN bridge is honest about being dormant.
//

import CryptoKit
import XCTest
@testable import POPOPX

/// 2027-01-15T08:00:00Z — the instant the health-brief fixtures pin, reused here so ages and
/// day strings stay stable.
private let fixedNow = Date(timeIntervalSince1970: 1_800_000_000)

private func briefFixture(
    day: String,
    steps: Int? = nil,
    heart: Int? = nil,
    sleep: Int? = nil,
    createdAtOffset: TimeInterval = 0
) -> PopopxHealthBrief {
    PopopxHealthBrief(
        id: "\(day)-\(createdAtOffset)",
        createdAt: fixedNow.addingTimeInterval(createdAtOffset),
        day: day,
        steps: steps,
        restingHeartRate: heart,
        sleepMinutes: sleep,
        text: "text",
        dialog: "dialog",
        source: .rules,
        language: "en"
    )
}

// MARK: - Fakes

private final class FakeTextEngine: PopopxLocalTextEngine, @unchecked Sendable {
    let tier: PopopxLocalAITier
    private let stateValue: PopopxLocalAIEngineState
    private let answer: String?
    private let lock = NSLock()
    private var callsStorage = 0

    init(tier: PopopxLocalAITier, state: PopopxLocalAIEngineState, answer: String? = nil) {
        self.tier = tier
        self.stateValue = state
        self.answer = answer
    }

    var calls: Int {
        lock.lock()
        defer { lock.unlock() }
        return callsStorage
    }

    func state() async -> PopopxLocalAIEngineState { stateValue }

    func complete(_ completion: PopopxLocalAICompletion) async -> String? {
        lock.lock()
        callsStorage += 1
        lock.unlock()
        return answer
    }
}

private final class RecordingTransport: PopopxMNNFileTransport, @unchecked Sendable {
    private let lock = NSLock()
    private var payloads: [String: Data]
    private var failure: Error?
    private var recorded: [URL] = []

    init(payloads: [String: Data], failure: Error? = nil) {
        self.payloads = payloads
        self.failure = failure
    }

    var callCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return recorded.count
    }

    var recordedURLs: [URL] {
        lock.lock()
        defer { lock.unlock() }
        return recorded
    }

    func setFailure(_ next: Error?) {
        lock.lock()
        failure = next
        lock.unlock()
    }

    func setPayloads(_ next: [String: Data]) {
        lock.lock()
        payloads = next
        lock.unlock()
    }

    func download(_ url: URL, to destination: URL, progress: @escaping @Sendable (Int64) -> Void) async throws {
        lock.lock()
        recorded.append(url)
        let injected = failure
        let payload = payloads[url.absoluteString]
        lock.unlock()
        if let injected { throw injected }
        guard let payload else {
            throw PopopxMNNTransportError.badStatus(404)
        }
        try FileManager.default.createDirectory(
            at: destination.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try payload.write(to: destination)
        progress(Int64(payload.count))
    }
}

/// Fails by host so one test can time out on the primary and succeed on the mirror.
private final class HostFailureTransport: PopopxMNNFileTransport, @unchecked Sendable {
    private let lock = NSLock()
    private let payloads: [String: Data]
    private let failing: [String: Error]
    private var recorded: [URL] = []

    init(payloads: [String: Data], failing: [String: Error]) {
        self.payloads = payloads
        self.failing = failing
    }

    var recordedURLs: [URL] {
        lock.lock()
        defer { lock.unlock() }
        return recorded
    }

    func download(_ url: URL, to destination: URL, progress: @escaping @Sendable (Int64) -> Void) async throws {
        lock.lock()
        recorded.append(url)
        lock.unlock()
        if let error = failing[url.host ?? ""] { throw error }
        guard let payload = payloads[url.absoluteString] else {
            throw PopopxMNNTransportError.badStatus(404)
        }
        try FileManager.default.createDirectory(
            at: destination.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try payload.write(to: destination)
        progress(Int64(payload.count))
    }
}

private final class FractionBox: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: [Double] = []

    var values: [Double] {
        lock.lock()
        defer { lock.unlock() }
        return storage
    }

    func append(_ value: Double) {
        lock.lock()
        storage.append(value)
        lock.unlock()
    }
}

// MARK: - Tests

final class PopopxLocalAITests: XCTestCase {
    private var scratchDirectories: [URL] = []

    override func tearDownWithError() throws {
        for directory in scratchDirectories {
            try? FileManager.default.removeItem(at: directory)
        }
        scratchDirectories = []
    }

    // MARK: Router

    private func router(
        apple: FakeTextEngine,
        mnn: FakeTextEngine,
        policy: @escaping PopopxLocalAIRouter.PolicyProvider = { .auto },
        mac: @escaping PopopxLocalAIRouter.MacNodeStateProvider = { .unavailable(reason: "none") }
    ) -> PopopxLocalAIRouter {
        PopopxLocalAIRouter(engines: [apple, mnn], policy: policy, macNodeState: mac)
    }

    func testRouterPrefersAppleThenMNN() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: nil), answer: "apple answer")
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .ready(note: "Qwen3"), answer: "mnn answer")
        let answer = await router(apple: apple, mnn: mnn)
            .complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 32))
        XCTAssertEqual(answer?.tier, .appleNative)
        XCTAssertEqual(answer?.text, "apple answer")
        XCTAssertEqual(apple.calls, 1)
        XCTAssertEqual(mnn.calls, 0)
    }

    func testRouterSkipsUnavailableRung() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .unavailable(reason: "off"), answer: "apple answer")
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .ready(note: nil), answer: "mnn answer")
        let answer = await router(apple: apple, mnn: mnn)
            .complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 32))
        XCTAssertEqual(answer?.tier, .mnnOnDevice)
        XCTAssertEqual(apple.calls, 0)
        XCTAssertEqual(mnn.calls, 1)
    }

    func testRouterSkipsEmptyAnswers() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: nil), answer: "   \n")
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .ready(note: nil), answer: "mnn answer")
        let answer = await router(apple: apple, mnn: mnn)
            .complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 32))
        XCTAssertEqual(answer?.tier, .mnnOnDevice)
        XCTAssertEqual(apple.calls, 1)
    }

    func testPinnedMNNStartsBelowApple() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: nil), answer: "apple answer")
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .ready(note: nil), answer: "mnn answer")
        let answer = await router(apple: apple, mnn: mnn, policy: { .preferred(.mnnOnDevice) })
            .complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 32))
        XCTAssertEqual(answer?.tier, .mnnOnDevice)
        XCTAssertEqual(apple.calls, 0, "a pinned MNN tier must never be answered by Apple")
    }

    func testPinnedRulesNeverCallsEngines() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: nil), answer: "apple answer")
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .ready(note: nil), answer: "mnn answer")
        let answer = await router(apple: apple, mnn: mnn, policy: { .preferred(.rulesFallback) })
            .complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 32))
        XCTAssertNil(answer)
        XCTAssertEqual(apple.calls, 0)
        XCTAssertEqual(mnn.calls, 0)
    }

    func testPolicyStorageRoundTrip() {
        let suite = "popopx.localai.tests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }

        XCTAssertEqual(PopopxLocalAISettings.policy(defaults: defaults), .auto)
        for policy: PopopxLocalAIPolicy in [.auto, .preferred(.macNode), .preferred(.appleNative),
                                            .preferred(.mnnOnDevice), .preferred(.rulesFallback)] {
            PopopxLocalAISettings.setPolicy(policy, defaults: defaults)
            XCTAssertEqual(PopopxLocalAISettings.policy(defaults: defaults), policy)
        }

        defaults.set("preferred:unknown-tier", forKey: PopopxLocalAISettings.policyKey)
        XCTAssertEqual(PopopxLocalAISettings.policy(defaults: defaults), .auto)
    }

    func testReportsWalkTheLadderInOrder() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: "Apple note"))
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .unavailable(reason: "dormant"))
        let reports = await router(apple: apple, mnn: mnn, mac: { .ready(note: "Studio") }).reports()
        XCTAssertEqual(reports.map(\.tier), [.macNode, .appleNative, .mnnOnDevice, .rulesFallback])
        XCTAssertEqual(reports[0].state.note, "Studio")
        XCTAssertEqual(reports[2].state.reason, "dormant")
        XCTAssertTrue(reports[3].state.isReady, "rules are the floor and can never fail")
    }

    // MARK: Catalog

    private func makeEntry(files: [PopopxMNNModelFile]) -> PopopxMNNModelEntry {
        PopopxMNNModelEntry(
            id: "test-model",
            displayName: "Test Model",
            license: "Apache-2.0",
            quantization: "HQ 4-bit",
            parametersBillion: 0.1,
            contextLength: 128,
            files: files
        )
    }

    private func modelFile(
        path: String,
        data: Data,
        sha256: String? = nil,
        bytes: Int64? = nil,
        url: String? = nil
    ) -> PopopxMNNModelFile {
        PopopxMNNModelFile(
            path: path,
            url: url ?? "https://models.example.invalid/models/\(path)",
            sha256: sha256 ?? sha256Hex(data),
            bytes: bytes ?? Int64(data.count)
        )
    }

    private func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private func signedEnvelope(
        models: [PopopxMNNModelEntry],
        signer: Curve25519.Signing.PrivateKey,
        keyId: String = PopopxMNNCatalogVerifier.pinnedKeyId
    ) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let payload = try encoder.encode(
            PopopxMNNModelManifest(version: 1, generatedAtMs: 1_800_000_000_000, models: models)
        )
        let envelope = PopopxMNNCatalogEnvelope(
            keyId: keyId,
            payload: payload.base64EncodedString(),
            sig: try signer.signature(for: payload).base64EncodedString()
        )
        return try JSONEncoder().encode(envelope)
    }

    func testBundledCatalogVerifiesUnderPinnedKey() throws {
        let data = try XCTUnwrap(PopopxMNNBundledCatalog.envelopeData)
        let manifest = try PopopxMNNCatalogVerifier().verify(data)
        XCTAssertEqual(manifest.version, 1)
        XCTAssertEqual(manifest.models.map(\.id), ["qwen3-1.7b-4bit", "qwen3-4b-4bit"])
        for model in manifest.models {
            XCTAssertEqual(model.license, "Apache-2.0")
            for file in model.files {
                XCTAssertEqual(file.sha256.count, 64)
                XCTAssertTrue(file.url.hasPrefix("https://"))
                XCTAssertGreaterThan(file.bytes, 0)
                XCTAssertEqual(
                    URL(string: file.url)?.host, "huggingface.co",
                    "mirror derivation only fires for the known primary host"
                )
            }
        }
    }

    func testCatalogRejectsTamperedPayloadAndUnknownKey() throws {
        let signer = Curve25519.Signing.PrivateKey()
        let verifier = PopopxMNNCatalogVerifier(
            publicKeyBase64: signer.publicKey.rawRepresentation.base64EncodedString()
        )
        let entry = makeEntry(files: [modelFile(path: "config.json", data: Data("{}".utf8))])
        let envelopeData = try signedEnvelope(models: [entry], signer: signer)

        var envelope = try JSONDecoder().decode(PopopxMNNCatalogEnvelope.self, from: envelopeData)
        XCTAssertNoThrow(try verifier.verify(envelopeData))

        var payload = try XCTUnwrap(Data(base64Encoded: envelope.payload))
        payload[payload.count - 1] ^= 0x01
        envelope = PopopxMNNCatalogEnvelope(
            keyId: envelope.keyId,
            payload: payload.base64EncodedString(),
            sig: envelope.sig
        )
        XCTAssertThrowsError(try verifier.verify(JSONEncoder().encode(envelope))) { error in
            XCTAssertEqual(error as? PopopxMNNCatalogError, .invalidSignature)
        }

        let unknownKey = try signedEnvelope(models: [entry], signer: signer, keyId: "other-key")
        XCTAssertThrowsError(try verifier.verify(unknownKey)) { error in
            XCTAssertEqual(error as? PopopxMNNCatalogError, .unsupportedKey("other-key"))
        }

        XCTAssertThrowsError(try verifier.verify(Data("not json".utf8))) { error in
            XCTAssertEqual(error as? PopopxMNNCatalogError, .malformedEnvelope)
        }
    }

    // MARK: Manager

    private func makeScratchDirectory() -> URL {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-mnn-tests-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        scratchDirectories.append(directory)
        return directory
    }

    private func makeManager(
        root: URL,
        files: [PopopxMNNModelFile],
        payloads: [String: Data],
        catalogOverride: Data? = nil,
        entry: PopopxMNNModelEntry? = nil,
        key: SymmetricKey? = nil
    ) throws -> (PopopxMNNModelManager, RecordingTransport) {
        let transport = RecordingTransport(payloads: payloads)
        let manager = try makeManager(
            root: root,
            files: files,
            transport: transport,
            catalogOverride: catalogOverride,
            entry: entry,
            key: key
        )
        return (manager, transport)
    }

    private func makeManager(
        root: URL,
        files: [PopopxMNNModelFile],
        transport: any PopopxMNNFileTransport,
        catalogOverride: Data? = nil,
        entry: PopopxMNNModelEntry? = nil,
        key: SymmetricKey? = nil
    ) throws -> PopopxMNNModelManager {
        let signer = Curve25519.Signing.PrivateKey()
        let signedEntry = entry ?? makeEntry(files: files)
        let envelope = try catalogOverride ?? signedEnvelope(models: [signedEntry], signer: signer)
        return PopopxMNNModelManager(
            rootDirectory: root,
            key: key ?? SymmetricKey(size: .bits256),
            transport: transport,
            catalogEnvelope: { envelope },
            verifier: PopopxMNNCatalogVerifier(
                publicKeyBase64: signer.publicKey.rawRepresentation.base64EncodedString()
            ),
            chunkBytes: 1024,
            now: { fixedNow }
        )
    }

    func testManagerRejectsCatalogBeforeDownloading() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG-PLAINTEXT".utf8)
        let files = [modelFile(path: "config.json", data: payload)]
        let (manager, transport) = try makeManager(
            root: root,
            files: files,
            payloads: ["https://models.example.invalid/models/config.json": payload],
            catalogOverride: Data("tampered".utf8)
        )
        do {
            _ = try await manager.install(makeEntry(files: files))
            XCTFail("a tampered catalog must not install")
        } catch let error as PopopxMNNError {
            XCTAssertEqual(error, .catalogUnavailable)
        }
        XCTAssertEqual(transport.callCount, 0, "the signature is checked before any download")
    }

    func testInstallSealsRoundTripsAndReportsProgress() async throws {
        let root = makeScratchDirectory()
        let config = Data(repeating: 0x41, count: 300) + Data("MNN-CONFIG-PLAINTEXT-MARKER".utf8)
        let weights = Data((0..<4_000).map { UInt8($0 % 251) }) + Data("MNN-WEIGHT-PLAINTEXT-MARKER".utf8)
        let files = [
            modelFile(path: "config.json", data: config),
            modelFile(path: "llm.mnn", data: weights),
        ]
        let payloads = [
            "https://models.example.invalid/models/config.json": config,
            "https://models.example.invalid/models/llm.mnn": weights,
        ]
        let (manager, _) = try makeManager(root: root, files: files, payloads: payloads)

        let fractions = FractionBox()
        let record = try await manager.install(makeEntry(files: files)) { value in
            fractions.append(value)
        }
        XCTAssertEqual(record.id, "test-model")
        XCTAssertEqual(manager.installed()["test-model"]?.files.count, 2)

        let values = fractions.values
        XCTAssertEqual(values.last, 1.0)
        XCTAssertEqual(values, values.sorted(), "progress must be monotonic")

        for file in files {
            let sealed = root.appendingPathComponent("models/test-model/\(file.path).ppxseal")
            let sealedData = try Data(contentsOf: sealed)
            XCTAssertEqual(sealedData.prefix(7), Data("PPXMNN1".utf8))
            XCTAssertNil(
                sealedData.range(of: Data("PLAINTEXT-MARKER".utf8)),
                "no weight or config byte may appear in plaintext inside the sealed file"
            )
        }

        let working = try manager.prepareWorkingDirectory("test-model")
        XCTAssertTrue(manager.hasWorkingDirectory)
        XCTAssertEqual(try Data(contentsOf: working.appendingPathComponent("config.json")), config)
        XCTAssertEqual(try Data(contentsOf: working.appendingPathComponent("llm.mnn")), weights)

        manager.releaseWorkingDirectory()
        XCTAssertFalse(manager.hasWorkingDirectory)
        XCTAssertFalse(FileManager.default.fileExists(atPath: working.path))
    }

    func testDigestMismatchLeavesNothingInstalled() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG".utf8)
        let files = [
            modelFile(path: "config.json", data: payload, sha256: String(repeating: "0", count: 64)),
        ]
        let (manager, transport) = try makeManager(
            root: root,
            files: files,
            payloads: ["https://models.example.invalid/models/config.json": payload]
        )
        do {
            _ = try await manager.install(makeEntry(files: files))
            XCTFail("a digest mismatch must fail the install")
        } catch let error as PopopxMNNError {
            XCTAssertEqual(error, .digestMismatch(path: "config.json"))
        }
        XCTAssertEqual(transport.callCount, 1)
        XCTAssertTrue(manager.installed().isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: root.appendingPathComponent("models/test-model").path))
    }

    func testSizeMismatchLeavesNothingInstalled() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG".utf8)
        let files = [modelFile(path: "config.json", data: payload, bytes: Int64(payload.count + 1))]
        let (manager, _) = try makeManager(
            root: root,
            files: files,
            payloads: ["https://models.example.invalid/models/config.json": payload]
        )
        do {
            _ = try await manager.install(makeEntry(files: files))
            XCTFail("a size mismatch must fail the install")
        } catch let error as PopopxMNNError {
            XCTAssertEqual(error, .sizeMismatch(path: "config.json"))
        }
        XCTAssertTrue(manager.installed().isEmpty)
    }

    // MARK: Mirror fallback and failure surface

    private func huggingFaceFile(path: String, data: Data) -> PopopxMNNModelFile {
        modelFile(
            path: path,
            data: data,
            url: "https://huggingface.co/taobao-mnn/Qwen3-1.7B-MNN/resolve/main/\(path)"
        )
    }

    private func mirrorURL(for file: PopopxMNNModelFile) -> String {
        PopopxMNNMirrors.candidates(for: URL(string: file.url)!)[1].absoluteString
    }

    func testMirrorCandidatesKeepTheSignedPath() {
        let file = huggingFaceFile(path: "config.json", data: Data("x".utf8))
        let candidates = PopopxMNNMirrors.candidates(for: URL(string: file.url)!)
        XCTAssertEqual(candidates.map(\.host), ["huggingface.co", "hf-mirror.com"])
        XCTAssertEqual(candidates[0].path, candidates[1].path, "the mirror must serve the same path")
        XCTAssertEqual(candidates[0].query, candidates[1].query)

        let foreign = URL(string: "https://models.example.invalid/models/config.json")!
        XCTAssertEqual(
            PopopxMNNMirrors.candidates(for: foreign), [foreign],
            "a non-Hugging-Face URL must not grow mirrors"
        )
    }

    func testPrimaryFailureFallsBackToMirrorAndSucceeds() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG-FALLBACK".utf8)
        let file = huggingFaceFile(path: "config.json", data: payload)
        // Only the mirror serves bytes; the primary answers 404 like a dead link.
        let (manager, transport) = try makeManager(
            root: root,
            files: [file],
            payloads: [mirrorURL(for: file): payload]
        )
        let fractions = FractionBox()
        let record = try await manager.install(makeEntry(files: [file])) { fractions.append($0) }

        XCTAssertEqual(record.id, "test-model")
        XCTAssertEqual(
            transport.recordedURLs.map(\.absoluteString),
            [file.url, mirrorURL(for: file)],
            "the signed primary is tried first, then the mirror"
        )
        XCTAssertEqual(fractions.values.last, 1.0)
        XCTAssertEqual(fractions.values, fractions.values.sorted(), "progress stays monotonic across the source switch")
        XCTAssertNotNil(manager.installed()["test-model"])
    }

    func testPrimaryTimeoutFallsBackToMirror() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG-TIMEOUT".utf8)
        let file = huggingFaceFile(path: "config.json", data: payload)
        let transport = HostFailureTransport(
            payloads: [mirrorURL(for: file): payload],
            failing: ["huggingface.co": URLError(.timedOut)]
        )
        let manager = try makeManager(root: root, files: [file], transport: transport)
        let record = try await manager.install(makeEntry(files: [file]))
        XCTAssertEqual(record.id, "test-model")
        XCTAssertEqual(transport.recordedURLs.map(\.host), ["huggingface.co", "hf-mirror.com"])
        XCTAssertNotNil(manager.installed()["test-model"])
    }

    func testAllSourcesUnreachableSurfacesNetworkFailure() async throws {
        let root = makeScratchDirectory()
        let file = huggingFaceFile(path: "config.json", data: Data("MNN".utf8))
        let transport = HostFailureTransport(
            payloads: [:],
            failing: [
                "huggingface.co": URLError(.timedOut),
                "hf-mirror.com": URLError(.cannotConnectToHost),
            ]
        )
        let manager = try makeManager(root: root, files: [file], transport: transport)
        do {
            _ = try await manager.install(makeEntry(files: [file]))
            XCTFail("dead sources must never install")
        } catch {
            XCTAssertEqual(error as? PopopxMNNError, .downloadFailed(path: "config.json", cause: .unreachable))
            XCTAssertEqual(PopopxMNNInstallFailure.classify(error), .network)
        }
        XCTAssertEqual(transport.recordedURLs.count, 2, "both sources were attempted")
        XCTAssertTrue(manager.installed().isEmpty)
    }

    func testAllSourcesFailingWithStatusSurfacesHTTPFailure() async throws {
        let root = makeScratchDirectory()
        let file = huggingFaceFile(path: "config.json", data: Data("MNN".utf8))
        let (manager, transport) = try makeManager(root: root, files: [file], payloads: [:])
        do {
            _ = try await manager.install(makeEntry(files: [file]))
            XCTFail("a 404 on every source must not install")
        } catch {
            XCTAssertEqual(error as? PopopxMNNError, .downloadFailed(path: "config.json", cause: .badStatus(404)))
            XCTAssertEqual(PopopxMNNInstallFailure.classify(error), .http(404))
        }
        XCTAssertEqual(transport.recordedURLs.count, 2)
        XCTAssertTrue(manager.installed().isEmpty)
    }

    func testAFailedHostIsTriedLastForLaterFiles() async throws {
        let a = huggingFaceFile(path: "a.bin", data: Data("A".utf8))
        let b = huggingFaceFile(path: "b.bin", data: Data("BB".utf8))
        // The mirror serves a but not b, so b exhausts both sources and the order is observable.
        let (manager, transport) = try makeManager(
            root: makeScratchDirectory(),
            files: [a, b],
            payloads: [mirrorURL(for: a): Data("A".utf8)]
        )
        do {
            _ = try await manager.install(makeEntry(files: [a, b]))
            XCTFail("b has no serving source, the install must fail")
        } catch {
            XCTAssertEqual(error as? PopopxMNNError, .downloadFailed(path: "b.bin", cause: .badStatus(404)))
        }
        XCTAssertEqual(
            transport.recordedURLs.map { $0.host ?? "" },
            ["huggingface.co", "hf-mirror.com", "hf-mirror.com", "huggingface.co"],
            "after the primary fails once it goes last for the remaining files"
        )
    }

    func testOneSourceServingWrongBytesRetriesTheNextSource() async throws {
        let good = Data("GOOD-BYTES".utf8)
        let bad = Data("EVIL-BYTES".utf8)
        let file = huggingFaceFile(path: "config.json", data: good)
        let (manager, transport) = try makeManager(
            root: makeScratchDirectory(),
            files: [file],
            payloads: [file.url: bad, mirrorURL(for: file): good]
        )
        let record = try await manager.install(makeEntry(files: [file]))
        XCTAssertEqual(record.id, "test-model")
        XCTAssertEqual(transport.recordedURLs.count, 2, "a corrupted source is skipped, the next one retried")
    }

    func testEverySourceServingWrongBytesIsAnIntegrityFailure() async throws {
        let good = Data("GOOD-BYTES".utf8)
        let bad = Data("EVIL-BYTES".utf8)
        let file = huggingFaceFile(path: "config.json", data: good)
        let (manager, _) = try makeManager(
            root: makeScratchDirectory(),
            files: [file],
            payloads: [file.url: bad, mirrorURL(for: file): bad]
        )
        do {
            _ = try await manager.install(makeEntry(files: [file]))
            XCTFail("wrong bytes on every source must not install")
        } catch {
            XCTAssertEqual(error as? PopopxMNNError, .digestMismatch(path: "config.json"))
            XCTAssertEqual(PopopxMNNInstallFailure.classify(error), .integrity)
        }
        XCTAssertTrue(manager.installed().isEmpty)
    }

    func testFailureClassificationNamesEveryReason() {
        XCTAssertEqual(
            PopopxMNNInstallFailure.classify(PopopxMNNError.downloadFailed(path: "x", cause: .unreachable)),
            .network
        )
        XCTAssertEqual(
            PopopxMNNInstallFailure.classify(PopopxMNNError.downloadFailed(path: "x", cause: .badStatus(503))),
            .http(503)
        )
        XCTAssertNil(
            PopopxMNNInstallFailure.classify(PopopxMNNError.downloadFailed(path: "x", cause: .cancelled)),
            "a cancelled install is not a failure to surface"
        )
        XCTAssertEqual(PopopxMNNInstallFailure.classify(PopopxMNNError.notEnoughSpace(required: 1)), .notEnoughSpace)
        XCTAssertEqual(PopopxMNNInstallFailure.classify(PopopxMNNError.sizeMismatch(path: "x")), .integrity)
        XCTAssertEqual(PopopxMNNInstallFailure.classify(PopopxMNNError.digestMismatch(path: "x")), .integrity)
        XCTAssertEqual(PopopxMNNInstallFailure.classify(PopopxMNNError.sealFailed(path: "x")), .saveFailed)
        XCTAssertEqual(PopopxMNNInstallFailure.classify(PopopxMNNError.catalogUnavailable), .unexpected)
        XCTAssertEqual(PopopxMNNInstallFailure.classify(URLError(.timedOut)), .unexpected)
    }

    @MainActor
    func testFailedInstallKeepsReasonUntilRetrySucceeds() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG-RETRY".utf8)
        let file = huggingFaceFile(path: "config.json", data: payload)
        let transport = RecordingTransport(payloads: [:])
        let manager = try makeManager(root: root, files: [file], transport: transport)
        let apple = FakeTextEngine(tier: .appleNative, state: .unavailable(reason: "off"))
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .unavailable(reason: "dormant"))
        let model = PopopxLocalAIEnginesModel(router: router(apple: apple, mnn: mnn), manager: manager)
        let entry = makeEntry(files: [file])

        await model.install(entry)
        XCTAssertEqual(
            model.failures[entry.id], .http(404),
            "a failed install must keep a named reason instead of silently resetting to the idle button"
        )
        XCTAssertNil(model.installed[entry.id])

        transport.setPayloads([mirrorURL(for: file): payload])
        await model.install(entry)
        XCTAssertNil(model.failures[entry.id], "a successful retry clears the failure")
        XCTAssertNotNil(model.installed[entry.id])
    }

    // MARK: Upgrade, installed state and the 4B catalog shape

    private func huggingFace4BFile(path: String, data: Data) -> PopopxMNNModelFile {
        modelFile(
            path: path,
            data: data,
            url: "https://huggingface.co/taobao-mnn/Qwen3-4B-MNN/resolve/main/\(path)"
        )
    }

    func testStorageBudgetCountsStagingAndSealedCopies() {
        let headroom = PopopxMNNStorageBudget.headroomBytes
        XCTAssertEqual(PopopxMNNStorageBudget.requiredBytes(totalBytes: 1_000, existingBytes: 0), 2_000 + headroom)
        XCTAssertEqual(
            PopopxMNNStorageBudget.requiredBytes(totalBytes: 1_000, existingBytes: 500), 2_000 + headroom,
            "a smaller previous copy is dominated by the new sealed copy"
        )
        XCTAssertEqual(
            PopopxMNNStorageBudget.requiredBytes(totalBytes: 1_000, existingBytes: 4_000), 5_000 + headroom,
            "an upgrade keeps the old sealed copy until the new one is sealed"
        )
        XCTAssertEqual(PopopxMNNStorageBudget.requiredBytes(totalBytes: 0, existingBytes: 0), headroom)
    }

    func testInstalledRecordMatchesOnlyItsOwnCatalogBytes() throws {
        let record = PopopxMNNInstalledModel(
            id: "test-model",
            displayName: "Test Model",
            files: [PopopxMNNInstalledFile(path: "config.json", sha256: sha256Hex(Data("A".utf8)), bytes: 1)],
            sealedAtMs: 0
        )
        XCTAssertTrue(record.matches(makeEntry(files: [modelFile(path: "config.json", data: Data("A".utf8))])))
        XCTAssertFalse(
            record.matches(makeEntry(files: [modelFile(path: "config.json", data: Data("B".utf8))])),
            "different signed bytes must not read as the installed version"
        )
        XCTAssertFalse(
            record.matches(makeEntry(files: [modelFile(path: "other.json", data: Data("A".utf8))])),
            "a different file set must not read as the installed version"
        )
        let foreign = PopopxMNNModelEntry(
            id: "another-model",
            displayName: "Another",
            license: "Apache-2.0",
            quantization: "HQ 4-bit",
            parametersBillion: 0.1,
            contextLength: 128,
            files: [modelFile(path: "config.json", data: Data("A".utf8))]
        )
        XCTAssertFalse(record.matches(foreign), "another model id must never match")
    }

    func testFourBModelInstallsThroughTheMirrorWithDigestCheckedFiles() async throws {
        let specs: [(String, Data)] = [
            ("config.json", Data("{}".utf8)),
            ("llm_config.json", Data("{\"threads\":4}".utf8)),
            ("llm.mnn", Data(repeating: 0x42, count: 2_048)),
            ("llm.mnn.weight", Data((0..<5_000).map { UInt8($0 % 241) })),
            ("tokenizer.mtok", Data("TOKENIZER".utf8)),
        ]
        let files = specs.map { huggingFace4BFile(path: $0.0, data: $0.1) }
        let entry = PopopxMNNModelEntry(
            id: "qwen3-4b-4bit",
            displayName: "Qwen3 4B · 4-bit",
            license: "Apache-2.0",
            quantization: "HQQ 4-bit, group 64",
            parametersBillion: 4,
            contextLength: 40_960,
            files: files
        )
        // The signed primary is dead (no payload); every mirror URL serves the real bytes.
        var payloads: [String: Data] = [:]
        for (index, file) in files.enumerated() {
            payloads[mirrorURL(for: file)] = specs[index].1
        }
        let (manager, transport) = try makeManager(
            root: makeScratchDirectory(),
            files: files,
            payloads: payloads,
            entry: entry
        )

        let record = try await manager.install(entry)
        XCTAssertEqual(record.id, "qwen3-4b-4bit")
        XCTAssertTrue(record.matches(entry), "every sealed digest equals the signed manifest")
        XCTAssertEqual(record.totalBytes, files.reduce(0) { $0 + $1.bytes })
        XCTAssertEqual(
            transport.recordedURLs.map { $0.host ?? "" },
            ["huggingface.co"] + Array(repeating: "hf-mirror.com", count: files.count),
            "the dead primary is tried once, then the mirror carries every file"
        )
        let work = try manager.prepareWorkingDirectory("qwen3-4b-4bit")
        defer { manager.releaseWorkingDirectory() }
        XCTAssertEqual(
            try Data(contentsOf: work.appendingPathComponent("llm.mnn.weight")),
            specs[3].1,
            "the sealed weight decrypts back to the served bytes"
        )
    }

    func testUpgradeReplacesTheSealedCopyAtomically() async throws {
        let root = makeScratchDirectory()
        let key = SymmetricKey(size: .bits256)
        let oldBytes = Data(repeating: 0x11, count: 3_000)
        let newBytes = Data(repeating: 0x22, count: 4_000)

        let oldFile = huggingFaceFile(path: "llm.mnn.weight", data: oldBytes)
        let (managerOld, _) = try makeManager(
            root: root,
            files: [oldFile],
            payloads: [mirrorURL(for: oldFile): oldBytes],
            key: key
        )
        _ = try await managerOld.install(makeEntry(files: [oldFile]))

        let newFile = huggingFaceFile(path: "llm.mnn.weight", data: newBytes)
        let (managerNew, _) = try makeManager(root: root, files: [newFile], payloads: [newFile.url: newBytes], key: key)
        XCTAssertEqual(managerNew.installed()["test-model"]?.matches(makeEntry(files: [oldFile])), true)
        XCTAssertEqual(managerNew.installed()["test-model"]?.matches(makeEntry(files: [newFile])), false,
                       "a stale install must read as upgradable, not as current")

        let record = try await managerNew.install(makeEntry(files: [newFile]))
        XCTAssertTrue(record.matches(makeEntry(files: [newFile])))
        XCTAssertEqual(managerNew.installed()["test-model"]?.files.map(\.sha256), [newFile.sha256])

        let work = try managerNew.prepareWorkingDirectory("test-model")
        XCTAssertEqual(try Data(contentsOf: work.appendingPathComponent("llm.mnn.weight")), newBytes,
                       "the upgrade must swap in the new sealed bytes")
        managerNew.releaseWorkingDirectory()

        let leftovers = FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil)?
            .compactMap { $0 as? URL }
            .filter { $0.lastPathComponent.contains(".sealing-") || $0.lastPathComponent.contains(".previous-") }
        XCTAssertEqual(leftovers?.count ?? 0, 0, "a successful upgrade leaves no seal/swap directories behind")
    }

    @MainActor
    func testInstalledLatestModelReportsCurrentState() async throws {
        let payload = Data("MNN-CONFIG-CURRENT".utf8)
        let file = huggingFaceFile(path: "config.json", data: payload)
        let (manager, _) = try makeManager(
            root: makeScratchDirectory(),
            files: [file],
            payloads: [mirrorURL(for: file): payload]
        )
        let apple = FakeTextEngine(tier: .appleNative, state: .unavailable(reason: "off"))
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .unavailable(reason: "dormant"))
        let model = PopopxLocalAIEnginesModel(router: router(apple: apple, mnn: mnn), manager: manager)
        let entry = makeEntry(files: [file])

        await model.install(entry)
        XCTAssertNil(model.failures[entry.id])
        XCTAssertTrue(model.isCurrent(entry), "a freshly installed model is up to date — no Upgrade affordance")

        let changed = makeEntry(files: [huggingFaceFile(path: "config.json", data: Data("MNN-CONFIG-NEXT".utf8))])
        XCTAssertFalse(model.isCurrent(changed), "different signed bytes must surface the Upgrade affordance")
    }

    func testFailureCopyNamesEveryReasonDistinctly() {
        let cases: [PopopxMNNInstallFailure] = [.network, .http(404), .notEnoughSpace, .integrity, .saveFailed, .unexpected]
        let messages = cases.map(PopopxMNNInstallFailureCopy.message)
        XCTAssertEqual(Set(messages).count, cases.count, "each cause must read differently, never one blanket line")
        XCTAssertTrue(messages.allSatisfy { !$0.isEmpty })
        XCTAssertTrue(PopopxMNNInstallFailureCopy.message(.http(404)).contains("404"))
        XCTAssertFalse(messages.contains { $0.contains("The model could not be installed.") },
                       "the old generic message must be gone")
    }

    // MARK: Inference policy × download decoupling

    /// The preferred tier routes chat answers; it must never gate fetching the weights. A phone
    /// pinned to the on-device rung (or even rules-only) is exactly the phone whose owner needs
    /// the download to work, so the Download entry point must keep walking the signed primary
    /// and the mirror under every pin. The pin is asserted alongside the install — the router's
    /// plan must really exclude the upper rungs — so the test cannot pass vacuously.
    @MainActor
    func testPinnedLocalTiersNeverBlockTheFourBDownload() async throws {
        let gate = PopopxMembershipGate.shared
        gate.resetForMembershipTests(firstEnabledAt: Date(), hasActiveSubscription: false, badgeEntitlementExpiresAtMs: nil)
        defer {
            gate.resetForMembershipTests(firstEnabledAt: Date(), hasActiveSubscription: false, badgeEntitlementExpiresAtMs: nil)
        }

        let specs: [(String, Data)] = [
            ("config.json", Data("{}".utf8)),
            ("llm.mnn.weight", Data((0..<4_096).map { UInt8($0 % 239) })),
        ]
        let files = specs.map { huggingFace4BFile(path: $0.0, data: $0.1) }
        let entry = PopopxMNNModelEntry(
            id: "qwen3-4b-4bit",
            displayName: "Qwen3 4B · 4-bit",
            license: "Apache-2.0",
            quantization: "HQQ 4-bit, group 64",
            parametersBillion: 4,
            contextLength: 40_960,
            files: files
        )

        for pinned: PopopxLocalAIPolicy in [.preferred(.mnnOnDevice), .preferred(.rulesFallback)] {
            let suite = "popopx.localai.tests.\(UUID().uuidString)"
            let defaults = UserDefaults(suiteName: suite)!
            defer { defaults.removePersistentDomain(forName: suite) }
            PopopxLocalAISettings.setPolicy(pinned, defaults: defaults)

            // The signed primary is dead (no payload); the mirror carries every file.
            var payloads: [String: Data] = [:]
            for (index, file) in files.enumerated() {
                payloads[mirrorURL(for: file)] = specs[index].1
            }
            let (manager, transport) = try makeManager(
                root: makeScratchDirectory(),
                files: files,
                payloads: payloads,
                entry: entry
            )

            let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: nil), answer: "apple")
            let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .unavailable(reason: "dormant"))
            let router = router(apple: apple, mnn: mnn, policy: { PopopxLocalAISettings.policy(defaults: defaults) })
            // Must-be-true control: the persisted pin really disables the upper rungs.
            switch pinned {
            case .preferred(.mnnOnDevice):
                XCTAssertEqual(router.plan().map { $0.tier }, [.mnnOnDevice],
                               "the MNN pin must exclude Apple from the answer path")
            case .preferred(.rulesFallback):
                XCTAssertTrue(router.plan().isEmpty,
                              "the rules pin must allow no engine at all")
            default:
                XCTFail("unexpected pin in this test")
            }

            let model = PopopxLocalAIEnginesModel(router: router, manager: manager)
            let expiry = await model.requestDownload(entry)
            XCTAssertNil(expiry, "\(pinned.storageValue): the membership gate, never the inference policy, decides downloads")
            XCTAssertNil(model.failures[entry.id],
                         "\(pinned.storageValue): the download must not fail at the routing layer")
            XCTAssertTrue(model.isCurrent(entry),
                          "\(pinned.storageValue): the install must commit under the pin")
            XCTAssertEqual(
                transport.recordedURLs.map { $0.host ?? "" },
                ["huggingface.co"] + Array(repeating: "hf-mirror.com", count: files.count),
                "\(pinned.storageValue): the signed primary and mirror walk are untouched by the tier"
            )
        }
    }

    func testSealerRejectsWrongAADAndTamperedChunks() throws {
        let key = SymmetricKey(size: .bits256)
        let sealer = PopopxMNNSealer(key: key, chunkBytes: 1024)
        let directory = makeScratchDirectory()
        let plain = directory.appendingPathComponent("plain.bin")
        let sealed = directory.appendingPathComponent("plain.bin.ppxseal")
        let decoded = directory.appendingPathComponent("decoded.bin")
        let plaintext = Data((0..<3_000).map { UInt8($0 % 199) })
        try plaintext.write(to: plain)

        try sealer.seal(plainURL: plain, to: sealed, fileAAD: "test-model|plain.bin")
        try sealer.open(sealedURL: sealed, to: decoded, fileAAD: "test-model|plain.bin")
        XCTAssertEqual(try Data(contentsOf: decoded), plaintext)

        XCTAssertThrowsError(
            try sealer.open(sealedURL: sealed, to: decoded, fileAAD: "test-model|other.bin"),
            "a different AAD must fail closed"
        )

        var tampered = try Data(contentsOf: sealed)
        tampered[tampered.count - 8] ^= 0xFF
        try tampered.write(to: sealed)
        XCTAssertThrowsError(
            try sealer.open(sealedURL: sealed, to: decoded, fileAAD: "test-model|plain.bin"),
            "a flipped ciphertext byte must fail the GCM tag"
        )
    }

    func testRemoveAndPanicWipeEraseEverything() async throws {
        let root = makeScratchDirectory()
        let payload = Data("MNN-CONFIG".utf8)
        let files = [modelFile(path: "config.json", data: payload)]
        let (manager, _) = try makeManager(
            root: root,
            files: files,
            payloads: ["https://models.example.invalid/models/config.json": payload]
        )

        _ = try await manager.install(makeEntry(files: files))
        try manager.remove("test-model")
        XCTAssertTrue(manager.installed().isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: root.appendingPathComponent("models/test-model").path))

        _ = try await manager.install(makeEntry(files: files))
        _ = try manager.prepareWorkingDirectory("test-model")
        _ = try manager.purge()
        XCTAssertFalse(manager.hasWorkingDirectory)
        XCTAssertFalse(FileManager.default.fileExists(atPath: root.path), "Panic Wipe removes the whole shelf")
        XCTAssertTrue(manager.installed().isEmpty)
    }

    // MARK: Dormant tiers

    func testMNNBridgeIsDormant() async {
        XCTAssertFalse(PopopxMNNEngine.bridgeCompiledIn, "the shipping build must not link MNN")
        let manager = PopopxMNNModelManager(
            rootDirectory: makeScratchDirectory(),
            key: SymmetricKey(size: .bits256)
        )
        let engine = PopopxMNNEngine(manager: manager)
        let state = await engine.state()
        XCTAssertFalse(state.isReady)
        XCTAssertFalse(state.reason?.isEmpty ?? true, "a dormant rung must say why")
        let answer = await engine.complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 16))
        XCTAssertNil(answer)
    }

    func testAppleEngineDegradesWithoutThrowing() async {
        let engine = PopopxAppleFoundationEngine()
        let state = await engine.state()
        if !state.isReady {
            XCTAssertFalse(state.reason?.isEmpty ?? true, "an unavailable rung must say why")
        }
        _ = await engine.complete(PopopxLocalAICompletion(prompt: "ping", maxTokens: 8))
    }

    // MARK: Health trend

    func testTrendSummaryNeedsTwoDistinctDays() {
        XCTAssertNil(PopopxHealthTrendAnalyzer.rulesSummary(
            [briefFixture(day: "2027-01-15", steps: 8_000)], language: .en
        ))
        XCTAssertNil(PopopxHealthTrendAnalyzer.rulesSummary(
            [
                briefFixture(day: "2027-01-15", steps: 8_000),
                briefFixture(day: "2027-01-15", steps: 9_000, createdAtOffset: 60),
            ],
            language: .en
        ))
        XCTAssertNil(PopopxHealthTrendAnalyzer.rulesSummary(
            [briefFixture(day: "2027-01-14"), briefFixture(day: "2027-01-15")], language: .en
        ), "two days with no metrics is still nothing to trend")

        let summary = PopopxHealthTrendAnalyzer.rulesSummary(
            [briefFixture(day: "2027-01-14", steps: 8_000), briefFixture(day: "2027-01-15", steps: 9_000)],
            language: .en
        )
        XCTAssertEqual(summary?.days, 2)
    }

    func testTrendSummaryAveragesNewestSevenDays() {
        let briefs = [
            briefFixture(day: "2027-01-13", steps: 1_000, heart: 50, sleep: 400),
            briefFixture(day: "2027-01-14", steps: 2_000, heart: 60, sleep: 420),
            briefFixture(day: "2027-01-15", steps: 3_000, heart: 70, sleep: 440),
            briefFixture(day: "2027-01-15", steps: 9_999, heart: 99, sleep: 999, createdAtOffset: -60),
        ]
        let summary = PopopxHealthTrendAnalyzer.rulesSummary(briefs, language: .en)
        let text = summary?.text ?? ""
        XCTAssertEqual(summary?.days, 3)
        XCTAssertTrue(text.contains("average steps 2000"), text)
        XCTAssertTrue(text.contains("average resting heart rate 60 bpm"), text)
        XCTAssertTrue(text.contains("average sleep 7 h"), text)
        XCTAssertTrue(text.contains("steps up 2000"), text)
        XCTAssertFalse(text.contains("9999"), "only the newest brief per day may count")
        XCTAssertFalse(text.contains("999"), "a stale same-day duplicate must not leak its values")

        let zh = PopopxHealthTrendAnalyzer.rulesSummary(briefs, language: .zh)
        XCTAssertTrue(zh?.text.contains("平均步数 2000") ?? false, zh?.text ?? "")

        var nineDays: [PopopxHealthBrief] = []
        for index in 1...9 {
            nineDays.append(briefFixture(day: String(format: "2027-01-%02d", index), steps: index * 1_000))
        }
        let windowed = PopopxHealthTrendAnalyzer.rulesSummary(nineDays, language: .en)
        XCTAssertEqual(windowed?.days, 7)
        // Newest seven: 9k…3k → average 6k.
        XCTAssertTrue(windowed?.text.contains("average steps 6000") ?? false, windowed?.text ?? "")
    }

    func testAnalyzerFallsBackToRulesDraft() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .unavailable(reason: "off"))
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .unavailable(reason: "dormant"))
        let analyzer = PopopxHealthTrendAnalyzer(
            history: {
                [
                    briefFixture(day: "2027-01-14", steps: 8_000),
                    briefFixture(day: "2027-01-15", steps: 9_000),
                ]
            },
            router: router(apple: apple, mnn: mnn),
            now: { fixedNow },
            macDispatch: { nil }
        )
        let trend = await analyzer.analyze()
        XCTAssertEqual(trend?.source, .rules)
        XCTAssertNil(trend?.tier)
        XCTAssertEqual(trend?.days, 2)
        XCTAssertTrue(trend?.text.contains("average steps") ?? false, trend?.text ?? "")
    }

    func testAnalyzerUsesReadyEnginePolish() async {
        let apple = FakeTextEngine(tier: .appleNative, state: .ready(note: nil), answer: "  Polished on device. \n")
        let mnn = FakeTextEngine(tier: .mnnOnDevice, state: .ready(note: nil), answer: "mnn answer")
        let analyzer = PopopxHealthTrendAnalyzer(
            history: {
                [
                    briefFixture(day: "2027-01-14", steps: 8_000),
                    briefFixture(day: "2027-01-15", steps: 9_000),
                ]
            },
            router: router(apple: apple, mnn: mnn),
            now: { fixedNow },
            macDispatch: { nil }
        )
        let trend = await analyzer.analyze()
        XCTAssertEqual(trend?.source, .assistant)
        XCTAssertEqual(trend?.tier, .appleNative)
        XCTAssertEqual(trend?.text, "Polished on device.")
        XCTAssertEqual(mnn.calls, 0)
    }
}

// MARK: - On-device model download gate

/// The engines page renders each idle model's Download button from this decision, so a passing
/// test here is the button being clickable — not merely enabled-looking. The rule under test is
/// Entitlement-First: any of an active subscription, remaining bought days, or the running trial
/// allows the download; the all-zero state is expired and its split names the remedy.
final class PopopxLocalAIModelDownloadGateTests: XCTestCase {
    private func entitlement(
        subscription: Bool = false,
        days: Int = 0,
        trial: Bool = false,
        everEntitled: Bool = false
    ) -> PopopxLocalAIModelGate.Entitlement {
        PopopxLocalAIModelGate.Entitlement(
            hasActiveSubscription: subscription,
            remainingDays: days,
            isTrialActive: trial,
            hasEverBeenEntitled: everEntitled
        )
    }

    func testTrialActiveDownloadButtonIsClickable() {
        let trial = entitlement(trial: true)
        XCTAssertEqual(PopopxLocalAIModelGate.decision(for: trial), .allowed)
        XCTAssertTrue(PopopxLocalAIModelGate.canDownload(for: trial))
    }

    func testRemainingDaysDownloadButtonIsClickable() {
        // No subscription, no trial — the bought time pack alone must keep the button live.
        let bought = entitlement(days: 30, trial: false, everEntitled: true)
        XCTAssertEqual(PopopxLocalAIModelGate.decision(for: bought), .allowed)
        XCTAssertTrue(PopopxLocalAIModelGate.canDownload(for: bought))
    }

    func testActiveSubscriptionDownloadButtonIsClickable() {
        let member = entitlement(subscription: true)
        XCTAssertEqual(PopopxLocalAIModelGate.decision(for: member), .allowed)
        XCTAssertTrue(PopopxLocalAIModelGate.canDownload(for: member))
    }

    func testAllArmsZeroIsTheExpiredSplit() {
        XCTAssertEqual(PopopxLocalAIModelGate.decision(for: entitlement()), .expired(.trialExpired))
        XCTAssertFalse(PopopxLocalAIModelGate.canDownload(for: entitlement()))
        XCTAssertEqual(
            PopopxLocalAIModelGate.decision(for: entitlement(everEntitled: true)),
            .expired(.subscriptionExpired)
        )
        XCTAssertFalse(PopopxLocalAIModelGate.canDownload(for: entitlement(everEntitled: true)))
    }

    func testRemainingDaysRoundsUpAndClamps() {
        let day: Int64 = 86_400_000
        XCTAssertEqual(PopopxLocalAIModelGate.remainingDays(untilMs: nil, nowMs: 0), 0)
        XCTAssertEqual(PopopxLocalAIModelGate.remainingDays(untilMs: 1_000, nowMs: 1_000), 0)
        XCTAssertEqual(PopopxLocalAIModelGate.remainingDays(untilMs: 999, nowMs: 1_000), 0)
        XCTAssertEqual(PopopxLocalAIModelGate.remainingDays(untilMs: 1_001, nowMs: 1_000), 1)
        XCTAssertEqual(PopopxLocalAIModelGate.remainingDays(untilMs: 30 * day, nowMs: 0), 30)
        XCTAssertEqual(PopopxLocalAIModelGate.remainingDays(untilMs: 30 * day + 1, nowMs: 0), 31)
    }
}

// MARK: - MNN memory-fit gate

/// Pins the arithmetic that keeps the send arrow from getting the app jetsam-killed. Measured on
/// iPhone16,1 (2026-12-08): with 3,460,495,496 bytes free at launch, loading the installed 4B
/// (2,463,961,383 weight bytes) collapsed the gauge to 1,222,389,616 and the process died with a
/// per-process-limit SIGKILL. The same gauge comfortably hosts the 1.7B (1,124,274,658).
final class PopopxMNNMemoryGateTests: XCTestCase {
    private let qwen4BWeights: Int64 = 2_463_961_383
    private let qwen1_7BWeights: Int64 = 1_124_274_658
    private let measuredFreeAtLaunch: Int64 = 3_460_495_496

    func testRequiredBytesIsWeightsPlusSixtyPercentPlusFloor() {
        let expected = qwen4BWeights + qwen4BWeights * 6 / 10 + 268_435_456
        XCTAssertEqual(PopopxMNNMemoryGate.requiredBytes(weights: qwen4BWeights), expected)
    }

    func testTheMeasuredFourBDoesNotFitTheMeasuredPhone() {
        XCTAssertFalse(
            PopopxMNNMemoryGate.admits(weights: qwen4BWeights, available: measuredFreeAtLaunch),
            "the exact combination that SIGKILLed the app must be refused before a load starts"
        )
    }

    func testTheOnePointSevenBFitsTheSameGauge() {
        XCTAssertTrue(PopopxMNNMemoryGate.admits(weights: qwen1_7BWeights, available: measuredFreeAtLaunch))
    }

    func testBoundaryIsInclusive() {
        let required = PopopxMNNMemoryGate.requiredBytes(weights: qwen1_7BWeights)
        XCTAssertTrue(PopopxMNNMemoryGate.admits(weights: qwen1_7BWeights, available: required))
        XCTAssertFalse(PopopxMNNMemoryGate.admits(weights: qwen1_7BWeights, available: required - 1))
    }

    func testNegativeWeightsClampToTheFloor() {
        XCTAssertEqual(PopopxMNNMemoryGate.requiredBytes(weights: -5), 268_435_456)
    }

    func testRefusalNamesTheModelAndOnlyFiresOnMisfit() {
        let refusal = PopopxMNNEngine.memoryRefusal(
            displayName: "Qwen3 4B · 4-bit",
            weights: qwen4BWeights,
            available: measuredFreeAtLaunch
        )
        XCTAssertNotNil(refusal)
        XCTAssertTrue(refusal?.contains("Qwen3 4B · 4-bit") == true)
        XCTAssertNil(PopopxMNNEngine.memoryRefusal(
            displayName: "Qwen3 1.7B · 4-bit",
            weights: qwen1_7BWeights,
            available: measuredFreeAtLaunch
        ))
        XCTAssertNil(
            PopopxMNNEngine.memoryRefusal(displayName: "Qwen3 4B · 4-bit", weights: qwen4BWeights, available: 0),
            "a platform that reports no limit must never be blocked"
        )
    }
}

// MARK: - The only-installed-model path

/// The 2026-12-10 field report: only the 4B sealed on the phone (device container listing, no
/// 1.7B anywhere), "Prefer MNN On-Device" pinned, yet the tier chip read "Not downloaded". These
/// tests pin both halves of the repair: the rung selects the sealed 4B with no 1.7B on disk, and
/// the chip may say "Not downloaded" only when no model exists — an installed model with a
/// dormant bridge reads "Model ready · engine dormant", one the memory gate refuses reads
/// "Installed · Not runnable". Bridge and free memory are injected so one fixture poses as a
/// phone that fits the model and as the measured iPhone16,1 that does not.
final class PopopxMNNInstalledFourBTests: XCTestCase {
    private var root: URL!

    /// The real 4B seal: 2,463,961,383 weight bytes plus the small support files.
    private var fourB: PopopxMNNInstalledModel {
        PopopxMNNInstalledModel(
            id: "qwen3-4b-4bit",
            displayName: "Qwen3 4B · 4-bit",
            files: [
                PopopxMNNInstalledFile(path: "config.json", sha256: String(repeating: "a", count: 64), bytes: 470),
                PopopxMNNInstalledFile(
                    path: "llm.mnn.weight",
                    sha256: String(repeating: "b", count: 64),
                    bytes: 2_463_961_383
                ),
            ],
            sealedAtMs: 1_764_000_000_000
        )
    }

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx-mnn-fourb-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let sealed = fourB
        let data = try JSONEncoder().encode([sealed.id: sealed])
        try data.write(to: root.appendingPathComponent("installed.json"))
    }

    override func tearDownWithError() throws {
        if let root { try? FileManager.default.removeItem(at: root) }
    }

    private func engine(bridge: Bool, available: Int64) -> PopopxMNNEngine {
        PopopxMNNEngine(
            manager: PopopxMNNModelManager(rootDirectory: root, key: SymmetricKey(size: .bits256)),
            bridgeAvailable: { bridge },
            availableMemory: { available }
        )
    }

    /// The field report's own hypothesis ("does the rung only look at the 1.7B slot?") answered:
    /// with only the 4B on disk, the 4B is the model the rung selects and reports.
    func testOnlyTheFourBSealedMeansTheFourBIsTheActiveModel() async {
        let engine = engine(bridge: true, available: Int64(64) << 30)
        XCTAssertEqual(
            engine.preferredInstalled()?.id,
            "qwen3-4b-4bit",
            "the rung must select the only sealed model; no 1.7B slot is special"
        )
        let state = await engine.state()
        XCTAssertTrue(state.isReady)
        XCTAssertEqual(state.note, "Qwen3 4B · 4-bit")
        XCTAssertEqual(
            PopopxLocalAIEngineBadge.badge(
                for: .mnnOnDevice, state: state, bridgeCompiledIn: true, anyModelInstalled: true
            ),
            .ready
        )
    }

    /// 3,460,495,496 bytes free at launch is the gauge this phone reported before the 4B load
    /// SIGKILLed the app (`PopopxMNNMemoryGateTests`). The chip must stay honest — installed,
    /// with the concrete memory reason under the row — and never fall back to "Not downloaded".
    func testTheOnlyFourBOnTheMeasuredPhoneReadsInstalledNotRunnable() async {
        let engine = engine(bridge: true, available: 3_460_495_496)
        let state = await engine.state()
        XCTAssertFalse(state.isReady)
        XCTAssertTrue(state.reason?.contains("Qwen3 4B · 4-bit") ?? false, state.reason ?? "")
        let badge = PopopxLocalAIEngineBadge.badge(
            for: .mnnOnDevice, state: state, bridgeCompiledIn: true, anyModelInstalled: true
        )
        XCTAssertEqual(badge, .installedNotRunnable)
        XCTAssertNotEqual(badge, .notDownloaded, "a 2.46 GB seal on disk is not a missing download")
    }

    /// A build without the bridge still runs the download and seal half, so the chip must credit
    /// the installed model and demote only the engine. Control: with nothing sealed, the same
    /// dormant state is the plain build note.
    func testAnInstalledModelWithADormantBridgeReadsModelReadyEngineDormant() async {
        let engine = engine(bridge: false, available: Int64(64) << 30)
        let state = await engine.state()
        XCTAssertFalse(state.isReady)
        XCTAssertFalse(state.reason?.isEmpty ?? true, "a dormant rung must say why")
        XCTAssertEqual(
            PopopxLocalAIEngineBadge.badge(
                for: .mnnOnDevice, state: state, bridgeCompiledIn: false, anyModelInstalled: true
            ),
            .modelReadyEngineDormant
        )
        XCTAssertEqual(
            PopopxLocalAIEngineBadge.badge(
                for: .mnnOnDevice, state: state, bridgeCompiledIn: false, anyModelInstalled: false
            ),
            .dormant
        )
    }

    /// "Not downloaded" has exactly one licensed reading: no model on disk. The same rung state
    /// with a seal present must never render it.
    func testNoSealedModelIsTheOnlyNotDownloadedReading() {
        let state = PopopxLocalAIEngineState.unavailable(reason: "No MNN model is installed.")
        XCTAssertEqual(
            PopopxLocalAIEngineBadge.badge(
                for: .mnnOnDevice, state: state, bridgeCompiledIn: true, anyModelInstalled: false
            ),
            .notDownloaded
        )
        XCTAssertNotEqual(
            PopopxLocalAIEngineBadge.badge(
                for: .mnnOnDevice, state: state, bridgeCompiledIn: true, anyModelInstalled: true
            ),
            .notDownloaded
        )
    }

    /// The user-pinned ladder end to end at the routing layer: "Prefer MNN On-Device" plans only
    /// the MNN rung, and that rung presents the sealed 4B as its active model — no Apple, no
    /// 1.7B assumption.
    func testThePinnedRouterWalksTheRungToTheFourB() async {
        let engine = engine(bridge: true, available: Int64(64) << 30)
        let router = PopopxLocalAIRouter(
            engines: [engine],
            policy: { .preferred(.mnnOnDevice) },
            macNodeState: { .unavailable(reason: "none") }
        )
        XCTAssertEqual(router.plan().map(\.tier), [.mnnOnDevice])
        let reports = await router.reports()
        let mnn = reports.first { $0.tier == .mnnOnDevice }
        XCTAssertTrue(mnn?.state.isReady ?? false)
        XCTAssertEqual(
            mnn?.state.note,
            "Qwen3 4B · 4-bit",
            "the pinned ladder must present the sealed 4B as its active model"
        )
    }
}
