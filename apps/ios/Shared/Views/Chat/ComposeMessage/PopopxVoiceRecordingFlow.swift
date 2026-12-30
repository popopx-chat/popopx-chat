//
//  PopopxVoiceRecordingFlow.swift
//  POPOPX (iOS)
//
//  The recording lifecycle behind the composer's voice key. The recorder itself
//  still lives in `AudioRecorder`; what lives here is the decision layer the
//  mic gesture and the control bar share: which file is live, whether a
//  release is a tap (keep recording, show the control bar) or the end of a
//  hold (send now), and what a release that races the asynchronous start must
//  do instead of being dropped.
//
//  The stuck-mic defect this file closes: a quick tap used to fire `onEnded`
//  before `start()` landed, so the release found `.idle` and did nothing while
//  the recorder went on to `.recording` with no finger left on the key — the
//  composer then refused the send key (it requires `.finished`) and the
//  recorder ran to the five-minute cap. Every transition now goes through one
//  state machine, and a release during start is remembered (`finishWhenStarted`
//  / `discardWhenStarted`) and applied the moment the capture exists.
//
//  The seams are per-instance closures so the whole machine is unit-tested
//  with a temp directory instead of a microphone: `startCapture` creates the
//  file, `stopCapture` stops it, `discardFile` removes it, `deliver` hands it
//  to the composer's send. ComposeView installs the real implementations right
//  before each start.
//

import Foundation

/// The three states a recording passes through. `finished` still owns its
/// file — the preview lets the user listen, send or discard before anything
/// is deleted.
enum PopopxVoiceRecordingPhase: Equatable {
    case idle
    case recording(fileName: String)
    case finished(fileName: String)
}

@MainActor
final class PopopxVoiceRecordingFlow {
    enum StartFailure: Equatable {
        case permission
        case error(String)
    }

    /// A press shorter than this, released without a cancel slide, is a tap.
    /// The tap keeps the recorder running and hands the user the control bar
    /// (timer / cancel / send); a longer press is a hold whose release sends.
    static let tapMaxDuration: TimeInterval = 0.35

    static func isTap(pressSeconds: TimeInterval, cancelled: Bool) -> Bool {
        !cancelled && pressSeconds < tapMaxDuration
    }

    /// `ChatModel.stopPreviousRecPlay` moves for two different reasons: a new capture points it at
    /// the file it is about to record (to silence earlier playback), and any other audio source
    /// claiming the session points it at something else. Only the second is another recorder taking
    /// over, so only the second ends the take in progress; the capture's own assignment must not.
    static func stopPreviousRecPlayEndsRecording(
        url: URL?,
        ownFileURL: URL?,
        recording: Bool
    ) -> Bool {
        guard recording else { return false }
        if let ownFileURL, url == ownFileURL { return false }
        return true
    }

    private(set) var phase: PopopxVoiceRecordingPhase = .idle
    private(set) var starting = false

    /// A hold release (or control-bar send) that arrived while `startCapture`
    /// was still in flight: deliver as soon as the capture exists.
    private var finishWhenStarted = false
    /// A cancel (or dismissal) that arrived while `startCapture` was still in
    /// flight: stop and delete as soon as the capture exists, instead of
    /// leaving an untended recorder behind.
    private var discardWhenStarted = false

    // Side-effect seams. ComposeView installs the real ones; tests install a
    // temp directory and callback probes. Typed `@MainActor` on purpose: every
    // seam writes view state, and a non-isolated context gaining isolation is
    // always a legal conversion, so both hosts can install them.
    var generateFileName: @MainActor () -> String = { "" }
    var startCapture: @MainActor (String) async -> StartFailure? = { _ in .error("voice capture is not configured") }
    var stopCapture: @MainActor () -> Void = {}
    var discardFile: @MainActor (String) -> Void = { _ in }
    var deliver: @MainActor (String) -> Void = { _ in }

    var isRecording: Bool {
        if case .recording = phase { return true }
        return false
    }

    var currentFileName: String? {
        switch phase {
        case .idle: return nil
        case let .recording(fileName), let .finished(fileName): return fileName
        }
    }

    /// Starts capture. On success the phase turns `.recording`; a release or
    /// cancel that already happened while the start was landing is honoured
    /// here, after the file exists, instead of being silently lost.
    @discardableResult
    func start() async -> StartFailure? {
        guard phase == .idle, !starting else { return nil }
        starting = true
        let fileName = generateFileName()
        let failure = await startCapture(fileName)
        starting = false
        if let failure {
            finishWhenStarted = false
            discardWhenStarted = false
            discardFile(fileName)
            return failure
        }
        if discardWhenStarted {
            discardWhenStarted = false
            stopCapture()
            discardFile(fileName)
            return nil
        }
        phase = .recording(fileName: fileName)
        if finishWhenStarted {
            finishWhenStarted = false
            finishAndSend()
        }
        return nil
    }

    /// Hold-release path: stop, keep the file, hand it to `deliver` (the
    /// composer's send). Called while the start is still landing, it defers
    /// to the end of `start()` instead of finding `.idle` and doing nothing.
    @discardableResult
    func finishAndSend() -> String? {
        switch phase {
        case .idle:
            if starting { finishWhenStarted = true }
            return nil
        case let .recording(fileName):
            stopCapture()
            phase = .finished(fileName: fileName)
            deliver(fileName)
            return fileName
        case let .finished(fileName):
            // Already stopped once (e.g. an interruption landed first); the
            // file stays available to the preview, so nothing is re-sent.
            return fileName
        }
    }

    /// Stop and keep the file for review — the interruption fallback
    /// (incoming call, backgrounding) and the dismissal/draft paths. Never
    /// sends, and never leaves the machine in `.recording`.
    @discardableResult
    func finish() -> String? {
        finishWhenStarted = false
        switch phase {
        case .idle:
            if starting { discardWhenStarted = true }
            return nil
        case let .recording(fileName):
            stopCapture()
            phase = .finished(fileName: fileName)
            return fileName
        case let .finished(fileName):
            return fileName
        }
    }

    /// Discard whatever exists, including a start that is still in flight
    /// (its capture is then stopped and deleted on arrival).
    func cancel() {
        finishWhenStarted = false
        if starting {
            discardWhenStarted = true
            return
        }
        switch phase {
        case .idle:
            return
        case let .recording(fileName), let .finished(fileName):
            stopCapture()
            discardFile(fileName)
            phase = .idle
        }
    }

    /// Forget the phase without touching files — the composer is resetting
    /// wholesale (`clearState`) and file ownership has already moved
    /// elsewhere. An in-flight capture keeps its discard-on-arrival flag.
    func reset() {
        finishWhenStarted = false
        phase = .idle
    }
}
