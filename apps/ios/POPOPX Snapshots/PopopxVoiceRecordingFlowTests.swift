import XCTest
@testable import POPOPX

/// The reported defect: in a 1:1 chat a tap on the mic started the recorder and then never let it stop —
/// the tap's `onEnded` fired before the asynchronous start landed, found `.idle`, and did nothing, while the
/// recorder went on to `.recording` with no finger on the key and the send key disabled (it requires
/// `.finished`). These tests drive `PopopxVoiceRecordingFlow` — the state machine the composer now uses —
/// through every race, with the recorder, the file store and the send replaced by temp-directory seams.
final class PopopxVoiceRecordingFlowTests: XCTestCase {

    /// Callback probes and the generated name, shared between a test and its seams.
    private final class Probes {
        var fileName = "voice-test.m4a"
        var delivered: [String] = []
        var stopCount = 0
    }

    /// A real file store in a temp directory: `startCapture` creates the file the preview will read,
    /// `stopCapture` only counts (the real recorder stops inside its own seam), `discardFile` removes it,
    /// `deliver` records the hand-off to the composer's send.
    @MainActor
    private func makeFlow() -> (flow: PopopxVoiceRecordingFlow, probes: Probes, dir: URL) {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("PopopxVoiceRecordingFlowTests-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let probes = Probes()
        let flow = PopopxVoiceRecordingFlow()
        flow.generateFileName = { probes.fileName }
        flow.startCapture = { fileName in
            try? Data(repeating: 0x5A, count: 64).write(to: dir.appendingPathComponent(fileName))
            return nil
        }
        flow.stopCapture = { probes.stopCount += 1 }
        flow.discardFile = { fileName in
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(fileName))
        }
        flow.deliver = { fileName in probes.delivered.append(fileName) }
        return (flow, probes, dir)
    }

    private func exists(_ dir: URL, _ fileName: String) -> Bool {
        FileManager.default.fileExists(atPath: dir.appendingPathComponent(fileName).path)
    }

    /// The control bar's send key and the hold release share `finishAndSend`: stop once, keep the file,
    /// hand it to the send. The file must still exist — the preview owns it until the message or a cancel
    /// decides its fate.
    @MainActor
    func testStartThenSendStopsAndDelivers() async {
        let (flow, probes, dir) = makeFlow()
        defer { try? FileManager.default.removeItem(at: dir) }

        let failure = await flow.start()
        XCTAssertNil(failure)
        XCTAssertEqual(flow.phase, .recording(fileName: "voice-test.m4a"))
        XCTAssertTrue(exists(dir, "voice-test.m4a"))

        let finished = flow.finishAndSend()
        XCTAssertEqual(finished, "voice-test.m4a")
        XCTAssertEqual(flow.phase, .finished(fileName: "voice-test.m4a"))
        XCTAssertEqual(probes.stopCount, 1)
        XCTAssertEqual(probes.delivered, ["voice-test.m4a"])
        XCTAssertTrue(exists(dir, "voice-test.m4a"))

        // A second send (release and the control bar both firing) must not deliver twice.
        flow.finishAndSend()
        XCTAssertEqual(probes.delivered, ["voice-test.m4a"])
    }

    /// Cancel from the control bar: the temp file is deleted and the machine returns to idle so the key
    /// starts a fresh take.
    @MainActor
    func testStartThenCancelRemovesFileAndResets() async {
        let (flow, probes, dir) = makeFlow()
        defer { try? FileManager.default.removeItem(at: dir) }

        let failure = await flow.start()
        XCTAssertNil(failure)
        XCTAssertEqual(flow.phase, .recording(fileName: "voice-test.m4a"))

        flow.cancel()
        XCTAssertEqual(flow.phase, .idle)
        XCTAssertEqual(probes.stopCount, 1)
        XCTAssertTrue(probes.delivered.isEmpty)
        XCTAssertFalse(exists(dir, "voice-test.m4a"))

        // The machine is reusable after a cancel.
        let second = await flow.start()
        XCTAssertNil(second)
        XCTAssertEqual(flow.phase, .recording(fileName: "voice-test.m4a"))
        flow.cancel()
        XCTAssertEqual(flow.phase, .idle)
    }

    /// The tap/hold boundary the input bar consults.
    @MainActor
    func testTapClassificationBoundaries() async {
        XCTAssertTrue(PopopxVoiceRecordingFlow.isTap(pressSeconds: 0, cancelled: false))
        XCTAssertTrue(PopopxVoiceRecordingFlow.isTap(pressSeconds: 0.349, cancelled: false))
        XCTAssertFalse(PopopxVoiceRecordingFlow.isTap(pressSeconds: 0.35, cancelled: false))
        XCTAssertFalse(PopopxVoiceRecordingFlow.isTap(pressSeconds: 2, cancelled: false))
        // A cancel slide is never a tap, however brief.
        XCTAssertFalse(PopopxVoiceRecordingFlow.isTap(pressSeconds: 0.05, cancelled: true))
    }

    /// The original defect reproduced against the machine: the release lands while `startCapture` is still in
    /// flight. It must be remembered and applied the moment the capture exists — not dropped.
    @MainActor
    func testReleaseRacingStartSendsWhenCaptureLands() async {
        final class Box: @unchecked Sendable {
            var continuation: CheckedContinuation<Void, Never>?
        }
        let (flow, probes, dir) = makeFlow()
        defer { try? FileManager.default.removeItem(at: dir) }
        let box = Box()
        flow.startCapture = { fileName in
            try? Data(repeating: 0x5A, count: 64).write(to: dir.appendingPathComponent(fileName))
            await withCheckedContinuation { box.continuation = $0 }
            return nil
        }

        let startTask = Task { await flow.start() }
        while box.continuation == nil { await Task.yield() }
        XCTAssertTrue(flow.starting)
        XCTAssertEqual(flow.phase, .idle)

        // The finger is already off the key: this is the release that used to be lost.
        XCTAssertNil(flow.finishAndSend())

        box.continuation?.resume()
        _ = await startTask.value

        XCTAssertEqual(flow.phase, .finished(fileName: "voice-test.m4a"))
        XCTAssertEqual(probes.delivered, ["voice-test.m4a"])
        XCTAssertEqual(probes.stopCount, 1)
        XCTAssertTrue(exists(dir, "voice-test.m4a"))
    }

    /// A cancel that lands during an in-flight start: the capture that appears afterwards is stopped and
    /// deleted on arrival, and nothing is delivered.
    @MainActor
    func testCancelRacingStartDiscardsOnArrival() async {
        final class Box: @unchecked Sendable {
            var continuation: CheckedContinuation<Void, Never>?
        }
        let (flow, probes, dir) = makeFlow()
        defer { try? FileManager.default.removeItem(at: dir) }
        let box = Box()
        flow.startCapture = { fileName in
            try? Data(repeating: 0x5A, count: 64).write(to: dir.appendingPathComponent(fileName))
            await withCheckedContinuation { box.continuation = $0 }
            return nil
        }

        let startTask = Task { await flow.start() }
        while box.continuation == nil { await Task.yield() }
        XCTAssertTrue(flow.starting)

        flow.cancel()
        box.continuation?.resume()
        _ = await startTask.value

        XCTAssertEqual(flow.phase, .idle)
        XCTAssertEqual(probes.stopCount, 1)
        XCTAssertTrue(probes.delivered.isEmpty)
        XCTAssertFalse(exists(dir, "voice-test.m4a"))
    }

    /// `ChatModel.stopPreviousRecPlay` moves both when this capture starts (its own file) and when
    /// another audio source claims the session. Only the other source may end the take in progress;
    /// the capture's own assignment arriving after start used to finish the recording and break a
    /// later hold release (already `.finished`, so nothing was delivered).
    @MainActor
    func testStopPreviousRecPlayEndsRecording() async {
        let own = URL(fileURLWithPath: "/tmp/voice-test.m4a")
        let other = URL(fileURLWithPath: "/tmp/other.m4a")
        // Own file pointed at while recording: the capture announcing itself, not a takeover.
        XCTAssertFalse(PopopxVoiceRecordingFlow.stopPreviousRecPlayEndsRecording(
            url: own, ownFileURL: own, recording: true))
        // Any other source while recording ends the take.
        XCTAssertTrue(PopopxVoiceRecordingFlow.stopPreviousRecPlayEndsRecording(
            url: other, ownFileURL: own, recording: true))
        XCTAssertTrue(PopopxVoiceRecordingFlow.stopPreviousRecPlayEndsRecording(
            url: nil, ownFileURL: own, recording: true))
        // Not recording yet (the capture's assignment fires before the phase flips): never ends.
        XCTAssertFalse(PopopxVoiceRecordingFlow.stopPreviousRecPlayEndsRecording(
            url: own, ownFileURL: nil, recording: false))
        XCTAssertFalse(PopopxVoiceRecordingFlow.stopPreviousRecPlayEndsRecording(
            url: other, ownFileURL: nil, recording: false))
    }

    /// The interruption fallback (incoming call, backgrounding): stop, keep the take for the preview,
    /// never deliver — and the machine must not stay in `.recording`.
    @MainActor
    func testInterruptionFinishesButDoesNotSend() async {
        let (flow, probes, dir) = makeFlow()
        defer { try? FileManager.default.removeItem(at: dir) }

        let failure = await flow.start()
        XCTAssertNil(failure)

        XCTAssertEqual(flow.finish(), "voice-test.m4a")
        XCTAssertEqual(flow.phase, .finished(fileName: "voice-test.m4a"))
        XCTAssertEqual(probes.stopCount, 1)
        XCTAssertTrue(probes.delivered.isEmpty)
        XCTAssertTrue(exists(dir, "voice-test.m4a"))

        // The user can still discard the kept take.
        flow.cancel()
        XCTAssertEqual(flow.phase, .idle)
        XCTAssertFalse(exists(dir, "voice-test.m4a"))
    }

    /// A recorder that refuses to start (permission denied, audio-session error) must leave no file and no phase.
    @MainActor
    func testStartFailureCleansUpAndResets() async {
        let (flow, probes, dir) = makeFlow()
        defer { try? FileManager.default.removeItem(at: dir) }
        flow.startCapture = { _ in .error("no input") }

        let failure = await flow.start()
        XCTAssertEqual(failure, .error("no input"))
        XCTAssertEqual(flow.phase, .idle)
        XCTAssertTrue(probes.delivered.isEmpty)
        XCTAssertFalse(exists(dir, "voice-test.m4a"))
    }
}
