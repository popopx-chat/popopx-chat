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
    private let payloads: [String: Data]
    private let lock = NSLock()
    private var recorded: [URL] = []

    init(payloads: [String: Data]) {
        self.payloads = payloads
    }

    var callCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return recorded.count
    }

    func download(_ url: URL, to destination: URL, progress: @escaping @Sendable (Int64) -> Void) async throws {
        lock.lock()
        recorded.append(url)
        lock.unlock()
        guard let data = payloads[url.absoluteString] else {
            throw PopopxMNNTransportError.badStatus(404)
        }
        try FileManager.default.createDirectory(
            at: destination.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try data.write(to: destination)
        progress(Int64(data.count))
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
        bytes: Int64? = nil
    ) -> PopopxMNNModelFile {
        PopopxMNNModelFile(
            path: path,
            url: "https://models.example.invalid/models/\(path)",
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
        catalogOverride: Data? = nil
    ) throws -> (PopopxMNNModelManager, RecordingTransport) {
        let signer = Curve25519.Signing.PrivateKey()
        let entry = makeEntry(files: files)
        let envelope = try catalogOverride ?? signedEnvelope(models: [entry], signer: signer)
        let transport = RecordingTransport(payloads: payloads)
        let manager = PopopxMNNModelManager(
            rootDirectory: root,
            key: SymmetricKey(size: .bits256),
            transport: transport,
            catalogEnvelope: { envelope },
            verifier: PopopxMNNCatalogVerifier(
                publicKeyBase64: signer.publicKey.rawRepresentation.base64EncodedString()
            ),
            chunkBytes: 1024,
            now: { fixedNow }
        )
        return (manager, transport)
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
