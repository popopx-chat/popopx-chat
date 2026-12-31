//
//  PopopxControls.swift
//  POPOPX (iOS)
//
//  The atomic control library every popopx screen is built from. Colour, type and
//  spacing come only from PopopxTheme.swift; no control here reads AppTheme, and no
//  user-facing string is hardcoded — copy arrives from the caller so the existing
//  localization catalogs keep working.
//
//  Docs/popopx-brand-spec.md §1.4, §2.3, §4, §5.
//

import SwiftUI
import UIKit

// MARK: - Press feedback

/// The scale leg of the triple feedback. Fires on pointer-down, not on release, so
/// the haptic and the visual are the same frame.
struct PopopxPressButtonStyle: ButtonStyle {
    /// `nil` for controls that already make their own haptic (a toggle, a slider).
    var feedback: PopopxHapticImpact? = .light

    func makeBody(configuration: Configuration) -> some View {
        PopopxPressBody(configuration: configuration, feedback: feedback)
    }
}

private struct PopopxPressBody: View {
    let configuration: ButtonStyleConfiguration
    let feedback: PopopxHapticImpact?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        configuration.label
            // Reduce Motion keeps the frame-by-frame acknowledgement without moving pixels:
            // a press still darkens, it just stops scaling.
            .scaleEffect(configuration.isPressed && !reduceMotion ? PopopxSpring.pressScale : 1)
            .brightness(configuration.isPressed && reduceMotion ? -0.06 : 0)
            .popopxAnimation(PopopxSpring.snappy, value: configuration.isPressed, reduceMotion: reduceMotion)
            .onChange(of: configuration.isPressed) { _, pressed in
                if pressed, let feedback { PopopxHaptics.impact(feedback) }
            }
    }
}

// MARK: - Button

enum PopopxButtonRole: Hashable {
    case primary, secondary, ghost, destructive
}

/// Edge detector behind `PopopxButton`'s completion flash. Kept separate so callers and
/// tests can pin the `flashesSuccess: false` contract without mounting a SwiftUI view.
struct PopopxButtonFlashGate: Equatable {
    private(set) var busyWasSeen = false

    mutating func busyChanged(_ isBusy: Bool, flashesSuccess: Bool) -> Bool {
        if isBusy {
            busyWasSeen = true
            return false
        }
        guard busyWasSeen else { return false }
        busyWasSeen = false
        return flashesSuccess
    }
}

struct PopopxButton: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var isEnabled

    private let title: String
    private let loadingTitle: String?
    private let systemImage: String?
    private let role: PopopxButtonRole
    private let fullWidth: Bool
    private let externalLoading: Bool
    private let flashesSuccess: Bool
    private let action: () async -> Void

    @State private var isRunning = false
    @State private var showsSuccess = false
    @State private var flashGate = PopopxButtonFlashGate()

    init(
        _ title: String,
        systemImage: String? = nil,
        role: PopopxButtonRole = .primary,
        fullWidth: Bool = true,
        isLoading: Bool = false,
        loadingTitle: String? = nil,
        flashesSuccess: Bool = true,
        action: @escaping () async -> Void
    ) {
        self.title = title
        self.loadingTitle = loadingTitle
        self.systemImage = systemImage
        self.role = role
        self.fullWidth = fullWidth
        self.externalLoading = isLoading
        self.flashesSuccess = flashesSuccess
        self.action = action
    }

    private var isBusy: Bool { externalLoading || isRunning }
    private var canFire: Bool { isEnabled && !isBusy }

    var body: some View {
        Button(action: run) { label }
            .buttonStyle(PopopxPressButtonStyle(feedback: role == .destructive ? .medium : .light))
            .disabled(!canFire)
            .opacity(isEnabled ? 1 : 0.45)
            // A busy control keeps its place and its wording budget: the spinner and the
            // in-flight phrase sit where the title was, so the row cannot jump mid-tap.
            .accessibilityLabel(isBusy ? (loadingTitle ?? title) : title)
            .onChange(of: isBusy) { _, busy in
                if flashGate.busyChanged(busy, flashesSuccess: flashesSuccess) {
                    flashSuccess()
                }
            }
    }

    @ViewBuilder private var label: some View {
        content
            .font(PopopxType.emphasis)
            .foregroundStyle(inkColor)
            .padding(.horizontal, PopopxMetrics.spaceM)
            .padding(.vertical, PopopxMetrics.spaceS)
            .frame(maxWidth: fullWidth ? .infinity : nil, minHeight: PopopxMetrics.minHitTarget)
            .background {
                switch role {
                case .secondary:
                    Color.clear.popopxGlass(
                        .frost,
                        in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl),
                        wash: PopopxPalette.brand
                    )
                default:
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                        .fill(fillColor)
                }
            }
            .overlay {
                // Top-lit sheen on filled roles: the fill reads as lit glass.
                if role == .primary || role == .destructive || showsSuccess {
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                        .fill(PopopxGlassTokens.gloss())
                        .allowsHitTesting(false)
                }
            }
            .overlay {
                if role == .secondary {
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                        .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.divider)
                }
            }
            .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
            .popopxAnimation(PopopxSpring.fluid, value: showsSuccess, reduceMotion: reduceMotion)
            .popopxAnimation(PopopxSpring.fluid, value: isBusy, reduceMotion: reduceMotion)
    }

    @ViewBuilder private var content: some View {
        ZStack {
            HStack(spacing: PopopxMetrics.spaceXS) {
                if let systemImage {
                    Image(systemName: systemImage)
                }
                Text(title)
            }
            .opacity(isBusy || showsSuccess ? 0 : 1)

            if isBusy {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    ProgressView()
                        .controlSize(.small)
                        .tint(inkColor)
                    if let loadingTitle {
                        Text(loadingTitle)
                            .lineLimit(1)
                            .minimumScaleFactor(0.8)
                    }
                }
            } else if showsSuccess {
                Image(systemName: "checkmark")
                    .fontWeight(.semibold)
            }
        }
    }

    /// The green is a *flash*, never a resting state: it marks the end of one action
    /// and leaves before the next one can be mistaken for it.
    private var fillColor: Color {
        if showsSuccess { return PopopxPalette.success }
        switch role {
        case .primary: return PopopxPalette.brand
        case .secondary: return PopopxPalette.card
        case .ghost: return Color.clear
        case .destructive: return PopopxPalette.dangerFill
        }
    }

    private var inkColor: Color {
        if showsSuccess { return PopopxPalette.onSuccess }
        switch role {
        case .primary: return PopopxPalette.onBrand
        case .secondary: return PopopxPalette.label
        case .ghost: return PopopxPalette.brand
        case .destructive: return PopopxPalette.onDanger
        }
    }

    @MainActor private func run() {
        guard canFire else { return }
        isRunning = true
        Task { @MainActor in
            // The button must come back even when the request never does: the same
            // 15 s ceiling as `PopopxAsyncActionButton`, and `defer` owns the release.
            defer { isRunning = false }
            await PopopxAsyncActionGate.race(action, timeout: PopopxAsyncActionGate.defaultTimeout)
        }
    }

    @MainActor private func flashSuccess() {
        showsSuccess = true
        PopopxHaptics.notice(.success)
        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(700))
            showsSuccess = false
        }
    }
}

// MARK: - Async action guard

/// One network action at a time, with a hard release.
///
/// The guard is the non-visual half of `PopopxAsyncActionButton`. A tap that finds it
/// busy does nothing; every exit path (return, thrown error, or the 15 s fallback) goes
/// through the same `finish`, so a stalled request cannot strand the button or its screen.
/// The token makes a late completion harmless after the fallback has already unlocked.
@Observable
final class PopopxAsyncActionGate {
    static let defaultTimeout: Duration = .seconds(15)

    private(set) var isRunning = false
    @ObservationIgnored private var generation: UInt = 0
    @ObservationIgnored private let timeout: Duration

    init(timeout: Duration = PopopxAsyncActionGate.defaultTimeout) {
        self.timeout = timeout
    }

    /// Synchronously takes the lock. `nil` means another tap is already in flight.
    func begin() -> UInt? {
        guard !isRunning else { return nil }
        generation &+= 1
        isRunning = true
        return generation
    }

    func finish(_ token: UInt) {
        guard isRunning, token == generation else { return }
        isRunning = false
    }

    /// Runs `action` under the guard. The timeout is a UI fallback, not a claim that the
    /// request finished: the button comes back while the network call may still be running.
    func run(_ action: @escaping () async throws -> Void) async {
        guard let token = begin() else { return }
        defer { finish(token) }
        await Self.race(action, timeout: timeout)
    }

    /// First of action / timeout wins; the loser's resume is discarded by the once flag.
    static func race(_ action: @escaping () async throws -> Void, timeout: Duration) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let once = PopopxOnceFlag()
            Task {
                _ = try? await action()
                once.fire { continuation.resume() }
            }
            Task {
                try? await Task.sleep(for: timeout)
                once.fire { continuation.resume() }
            }
        }
    }

    /// The value-returning form: a screen that already owns a busy flag and a result type
    /// keeps both, and only the release is put on the clock. `nil` means the deadline passed
    /// before the action answered; the action itself is not cancelled, so a late answer can
    /// still land in the screen's own state.
    static func raceValue<T>(_ action: @escaping () async -> T, timeout: Duration) async -> T? {
        await withCheckedContinuation { (continuation: CheckedContinuation<T?, Never>) in
            let once = PopopxOnceFlag()
            let box = PopopxValueBox<T>()
            Task {
                box.store(await action())
                once.fire { continuation.resume(returning: box.value) }
            }
            Task {
                try? await Task.sleep(for: timeout)
                once.fire { continuation.resume(returning: box.value) }
            }
        }
    }
}

/// Carries the action's answer across the first-wins race; the lock also makes a store that
/// lands just after the deadline safe to read or discard.
private final class PopopxValueBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: T?

    func store(_ value: T) {
        lock.lock()
        stored = value
        lock.unlock()
    }

    var value: T? {
        lock.lock()
        defer { lock.unlock() }
        return stored
    }
}

/// A continuation may only be resumed once; the action and the fallback race to be first.
private final class PopopxOnceFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var fired = false

    func fire(_ body: () -> Void) {
        lock.lock()
        if fired {
            lock.unlock()
            return
        }
        fired = true
        lock.unlock()
        body()
    }
}

/// One-shot latch for the QR scanner sheet: `CodeScannerView` keeps delivering frames until the
/// sheet finishes dismissing, so the first accepted scan claims the latch and everything that
/// arrives afterwards is dropped. (The redeem scanner enforces the same rule inside its capture
/// coordinator, where the session itself is stopped on the first hit.)
struct PopopxScanLatch {
    private(set) var isSpent = false

    /// True exactly once per arming; every later frame is refused.
    mutating func take() -> Bool {
        guard !isSpent else { return false }
        isSpent = true
        return true
    }
}

/// Shared copy and alert payload for the live QR scanners. Keeping the timeout and the
/// failure sentence in one place stops the four scanner hosts from drifting apart.
enum PopopxScannerCopy {
    static let processing = NSLocalizedString("Processing", comment: "QR scanner processing prompt")
    static let invalidTitle = NSLocalizedString("Invalid QR code", comment: "QR scanner error title")
    static let errorTitle = NSLocalizedString("Error", comment: "QR scanner error title")
    static let timeoutMessage = NSLocalizedString("Scanning timed out. Please try again.", comment: "QR scanner timeout message")

    static func failureMessage(_ detail: String) -> String {
        String(format: NSLocalizedString("Error scanning code: %@", comment: "QR scanner failure message"), detail)
    }
}

/// The overlay shown over the camera after the first accepted frame, while the host
/// decodes and routes the payload.
struct PopopxScannerProcessingOverlay: View {
    var caption: String = PopopxScannerCopy.processing

    var body: some View {
        ZStack {
            Color.black.opacity(0.35)
            HStack(spacing: PopopxMetrics.spaceS) {
                ProgressView()
                Text(verbatim: caption)
                    .font(PopopxType.secondary)
            }
            .padding(.horizontal, PopopxMetrics.spaceM)
            .padding(.vertical, PopopxMetrics.spaceS)
            .background(.ultraThinMaterial, in: Capsule())
        }
        .accessibilityElement(children: .combine)
    }
}

/// One scanner error presentation. `id` is fresh per event so the same timeout or
/// failure can be shown again after the lock is released.
struct PopopxScannerErrorAlert: Identifiable {
    let title: String
    let message: String?
    let id = UUID()

    static var timeout: PopopxScannerErrorAlert {
        PopopxScannerErrorAlert(title: PopopxScannerCopy.errorTitle, message: PopopxScannerCopy.timeoutMessage)
    }

    static func invalid(_ message: String? = nil) -> PopopxScannerErrorAlert {
        PopopxScannerErrorAlert(title: PopopxScannerCopy.invalidTitle, message: message)
    }

    static func failure(_ error: Error) -> PopopxScannerErrorAlert {
        PopopxScannerErrorAlert(
            title: PopopxScannerCopy.errorTitle,
            message: PopopxScannerCopy.failureMessage(error.localizedDescription)
        )
    }
}

/// The 15-second ceiling for one scanner parse. The action is not cancelled when the
/// deadline fires; callers compare their generation token so a late answer is ignored.
enum PopopxScannerTimeout {
    static let duration: Duration = .seconds(15)

    @MainActor
    static func schedule(_ action: @escaping @MainActor () -> Void) {
        Task { @MainActor in
            try? await Task.sleep(for: duration)
            guard !Task.isCancelled else { return }
            action()
        }
    }
}

/// A custom-label button that runs one async action and cannot be double-fired.
///
/// Two clocks run together: the action itself, and a 15 s fallback that releases the
/// button even if the action never returns. The label stays in place, faded, while a
/// miniature `ProgressView` and the in-progress phrase take its place, so the row cannot
/// jump under the user's finger mid-request. All copy comes from the caller (the default
/// "In progress" is an existing key in all 21 catalogs), and the horizontal stack mirrors
/// itself under RTL because it uses leading/trailing order rather than absolute offsets.
struct PopopxAsyncActionButton<Label: View>: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var isEnabled

    @State private var gate = PopopxAsyncActionGate()
    @State private var externalGeneration: UInt = 0
    @State private var externalTimedOut = false

    private let mode: Mode
    private let loadingText: String
    private let role: ButtonRole?
    @ViewBuilder private let label: () -> Label

    private enum Mode {
        case async(() async throws -> Void)
        case bound(Binding<Bool>, () -> Void)
    }

    init(
        loadingText: String = NSLocalizedString("In progress", comment: "async button in-progress phrase"),
        role: ButtonRole? = nil,
        action: @escaping () async throws -> Void,
        @ViewBuilder label: @escaping () -> Label
    ) {
        self.loadingText = loadingText
        self.role = role
        self.mode = .async(action)
        self.label = label
    }

    /// The screen already owns the busy flag: the button only mirrors it (and still
    /// releases itself after 15 s, so a stuck flag cannot freeze the control forever).
    init(
        loadingText: String = NSLocalizedString("In progress", comment: "async button in-progress phrase"),
        role: ButtonRole? = nil,
        isLoading: Binding<Bool>,
        action: @escaping () -> Void,
        @ViewBuilder label: @escaping () -> Label
    ) {
        self.loadingText = loadingText
        self.role = role
        self.mode = .bound(isLoading, action)
        self.label = label
    }

    private var externalLoading: Bool {
        if case let .bound(isLoading, _) = mode { return isLoading.wrappedValue }
        return false
    }

    private var isBusy: Bool {
        if case .bound = mode { return (externalLoading && !externalTimedOut) || gate.isRunning }
        return gate.isRunning
    }

    var body: some View {
        Button(role: role, action: fire) {
            ZStack {
                label()
                    .opacity(isBusy ? 0.25 : 1)
                    .allowsHitTesting(false)

                if isBusy {
                    HStack(spacing: PopopxMetrics.spaceXS) {
                        ProgressView()
                            .controlSize(.mini)
                        Text(loadingText)
                            .font(PopopxType.meta)
                            .lineLimit(1)
                            .minimumScaleFactor(0.8)
                    }
                    .transition(.opacity)
                    .accessibilityHidden(true)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: nil))
        .disabled(!isEnabled || isBusy)
        .opacity(isEnabled ? (isBusy ? 0.55 : 1) : 0.45)
        .animation(.easeInOut(duration: 0.2), value: isBusy)
        .task(id: externalLoading) {
            // Bound mode's clock: a busy flag that stays up for 15 s is treated as stuck
            // and the control is released. A flag that goes down resets the next window.
            guard externalLoading else {
                externalGeneration &+= 1
                externalTimedOut = false
                return
            }
            externalGeneration &+= 1
            let token = externalGeneration
            externalTimedOut = false
            try? await Task.sleep(for: PopopxAsyncActionGate.defaultTimeout)
            guard !Task.isCancelled, token == externalGeneration else { return }
            externalTimedOut = true
        }
        .accessibilityValue(isBusy ? loadingText : "")
    }

    @MainActor private func fire() {
        guard isEnabled, !isBusy else { return }
        switch mode {
        case let .async(action):
            guard let token = gate.begin() else { return }
            PopopxHaptics.impact(.light)
            Task { @MainActor in
                defer { gate.finish(token) }
                await PopopxAsyncActionGate.race(action, timeout: PopopxAsyncActionGate.defaultTimeout)
            }
        case let .bound(_, action):
            guard let token = gate.begin() else { return }
            PopopxHaptics.impact(.light)
            action()
            // Hand the lock to the caller's flag on the next turn: a well-behaved action
            // sets it synchronously, this only closes the same-runloop double-tap window.
            Task { @MainActor in
                await Task.yield()
                gate.finish(token)
            }
        }
    }
}

// MARK: - Text input

struct PopopxTextField: View {
    @Binding private var text: String
    private let label: String
    private let prompt: String
    private let systemImage: String?
    private let isSecure: Bool
    private let keyboard: UIKeyboardType
    private var onSubmit: ((String) -> Void)?

    @FocusState private var isFocused: Bool

    init(
        _ label: String,
        prompt: String = "",
        text: Binding<String>,
        systemImage: String? = nil,
        isSecure: Bool = false,
        keyboard: UIKeyboardType = .default,
        onSubmit: ((String) -> Void)? = nil
    ) {
        self.label = label
        self.prompt = prompt
        self._text = text
        self.systemImage = systemImage
        self.isSecure = isSecure
        self.keyboard = keyboard
        self.onSubmit = onSubmit
    }

    var body: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            if let systemImage {
                Image(systemName: systemImage)
                    .font(PopopxType.body)
                    .foregroundStyle(isFocused ? PopopxPalette.brand : PopopxPalette.labelSecondary)
                    .frame(width: PopopxMetrics.spaceXL)
            }
            field
                .focused($isFocused)
        }
        .padding(.horizontal, PopopxMetrics.spaceS)
        .frame(minHeight: PopopxMetrics.minHitTarget)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                .strokeBorder(
                    isFocused ? PopopxPalette.brand : PopopxPalette.labelHint,
                    lineWidth: isFocused ? PopopxMetrics.stroke : PopopxMetrics.divider
                )
        )
        .accessibilityLabel(label)
    }

    @ViewBuilder private var field: some View {
        if isSecure {
            SecureField(prompt, text: $text)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .onSubmit(submit)
        } else {
            TextField(prompt, text: $text)
                .keyboardType(keyboard)
                .textInputAutocapitalization(keyboard == .emailAddress || keyboard == .URL ? .never : .sentences)
                .autocorrectionDisabled(keyboard == .URL)
                .onSubmit(submit)
        }
    }

    private func submit() {
        onSubmit?(text)
    }
}

struct PopopxTextArea: View {
    @Binding private var text: String
    private let label: String
    private let prompt: String

    @FocusState private var isFocused: Bool

    init(_ label: String, prompt: String = "", text: Binding<String>) {
        self.label = label
        self.prompt = prompt
        self._text = text
    }

    var body: some View {
        TextField(prompt, text: $text, axis: .vertical)
            .font(PopopxType.body)
            .lineLimit(3...8)
            .focused($isFocused)
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(
                        isFocused ? PopopxPalette.brand : PopopxPalette.labelHint,
                        lineWidth: isFocused ? PopopxMetrics.stroke : PopopxMetrics.divider
                    )
            )
            .accessibilityLabel(label)
    }
}

// MARK: - Selection

/// The SF Symbol chip in front of a settings row. Each case is a fill and the ink
/// that actually clears AA on it, so a badge can never be assembled wrongly.
enum PopopxIconTint: Hashable {
    case brand, mesh, danger, success, neutral

    var fill: Color {
        switch self {
        case .brand: PopopxPalette.brand
        case .mesh: PopopxPalette.mesh
        case .danger: PopopxPalette.dangerFill
        case .success: PopopxPalette.success
        case .neutral: PopopxPalette.separator
        }
    }

    var ink: Color {
        switch self {
        case .brand: PopopxPalette.onBrand
        case .mesh: PopopxPalette.onMesh
        case .danger: PopopxPalette.onDanger
        case .success: PopopxPalette.onSuccess
        case .neutral: PopopxPalette.label
        }
    }
}

private struct PopopxIconBadge: View {
    let systemName: String
    let tint: PopopxIconTint

    var body: some View {
        Image(systemName: systemName)
            .font(PopopxType.microTag)
            .imageScale(.medium)
            .foregroundStyle(tint.ink)
            .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
            .background(tint.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
            .accessibilityHidden(true)
    }
}

private struct PopopxRowLabel: View {
    let title: String
    var note: String?

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            Text(title)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
            if let note {
                Text(note)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

struct PopopxToggle: View {
    @Binding private var isOn: Bool
    private let label: String

    init(_ label: String, isOn: Binding<Bool>) {
        self.label = label
        self._isOn = isOn
    }

    var body: some View {
        Toggle(label, isOn: $isOn)
            .font(PopopxType.body)
            .tint(PopopxPalette.brand)
    }
}

/// Whole-row switch. The row is the `Toggle`'s own label, so the 44pt hit area and
/// the VoiceOver state come from the system rather than a hand-rolled gesture.
struct PopopxToggleRow: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    @Binding private var isOn: Bool
    private let title: String
    private let note: String?
    private let badge: (String, PopopxIconTint)?

    init(
        _ title: String,
        note: String? = nil,
        systemImage: String? = nil,
        tint: PopopxIconTint = .brand,
        isOn: Binding<Bool>
    ) {
        self.title = title
        self.note = note
        self.badge = systemImage.map { ($0, tint) }
        self._isOn = isOn
    }

    var body: some View {
        Toggle(isOn: $isOn) {
            HStack(spacing: PopopxMetrics.spaceS) {
                if let badge {
                    PopopxIconBadge(systemName: badge.0, tint: badge.1)
                }
                PopopxRowLabel(title: title, note: note)
                Spacer(minLength: PopopxMetrics.spaceXS)
            }
        }
        .toggleStyle(.switch)
        .tint(PopopxPalette.brand)
        .popopxAnimation(PopopxSpring.snappy, value: isOn, reduceMotion: reduceMotion)
        .padding(.vertical, PopopxMetrics.spaceXS)
        .contentShape(Rectangle())
    }
}

struct PopopxCheckbox: View {
    @Binding private var isOn: Bool
    private let title: String
    private let note: String?

    init(_ title: String, note: String? = nil, isOn: Binding<Bool>) {
        self.title = title
        self.note = note
        self._isOn = isOn
    }

    var body: some View {
        Toggle(isOn: $isOn) {
            PopopxRowLabel(title: title, note: note)
        }
        .toggleStyle(PopopxCheckboxToggleStyle())
        .padding(.vertical, PopopxMetrics.spaceXS)
    }
}

struct PopopxCheckboxToggleStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            configuration.label
            Spacer(minLength: PopopxMetrics.spaceXS)
            Image(systemName: "checkmark")
                .font(PopopxType.microTag)
                .fontWeight(.bold)
                .foregroundStyle(configuration.isOn ? PopopxPalette.onBrand : Color.clear)
                .frame(width: PopopxMetrics.spaceM, height: PopopxMetrics.spaceM)
                .background(
                    configuration.isOn ? PopopxPalette.brand : Color.clear,
                    in: .rect(cornerRadius: PopopxMetrics.radiusChip)
                )
                // An unchecked box still has to read as a box: `separator` would be
                // 1.19:1 on a card, `labelHint` is 3.42:1.
                .overlay(
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusChip)
                        .strokeBorder(
                            PopopxPalette.labelHint,
                            lineWidth: PopopxMetrics.stroke
                        )
                        .opacity(configuration.isOn ? 0 : 1)
                )
        }
        .contentShape(Rectangle())
        // A custom `ToggleStyle` gets no built-in gesture: without this the row draws a checkbox
        // that does nothing when tapped. VoiceOver activate also arrives here as one tap, so the
        // state changes exactly once per activation.
        .onTapGesture { configuration.isOn.toggle() }
    }
}

/// One option in a single-choice group, drawn as its own card since 2026-12-01: the selected row
/// carries a solid brand checkmark, a light brand-tinted fill and a 1.5pt brand border; every other
/// row carries a clear gray border on a clear fill. Applied app-wide through this one component, so
/// a tier picker, a role picker and a timeout picker cannot drift apart.
struct PopopxRadioRow: View {
    @Environment(\.colorScheme) private var colorScheme
    private let title: String
    private let note: String?
    private let isSelected: Bool
    private let action: () -> Void

    init(
        _ title: String,
        note: String? = nil,
        selected: Bool,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.note = note
        self.isSelected = selected
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceS) {
                PopopxRowLabel(title: title, note: note)
                Spacer(minLength: PopopxMetrics.spaceXS)
                if isSelected {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(PopopxPalette.brand)
                        .frame(width: PopopxMetrics.spaceM, height: PopopxMetrics.spaceM)
                        .accessibilityHidden(true)
                } else {
                    // The empty ring keeps the radio affordance; it is decoration only, so the
                    // button's label and selected trait carry the state.
                    Circle()
                        .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.stroke)
                        .frame(width: PopopxMetrics.spaceM, height: PopopxMetrics.spaceM)
                        .accessibilityHidden(true)
                }
            }
            .padding(.vertical, PopopxMetrics.spaceS)
            .padding(.horizontal, PopopxMetrics.spaceM)
            .background(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                    .fill(isSelected
                          ? PopopxPalette.brand.opacity(colorScheme == .dark ? 0.18 : 0.08)
                          : Color.clear)
            )
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                    .strokeBorder(
                        isSelected ? PopopxPalette.brand : PopopxPalette.labelHint,
                        lineWidth: isSelected ? PopopxMetrics.stroke : PopopxMetrics.divider
                    )
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }
}

/// A settings disclosure row: title, current value, chevron. The caller owns the
/// navigation, so this stays a button and never a hidden `Picker`.
struct PopopxPickerRow: View {
    private let title: String
    private let value: String?
    private let badge: (String, PopopxIconTint)?
    private let stacked: Bool
    private let action: () -> Void

    init(
        _ title: String,
        value: String? = nil,
        systemImage: String? = nil,
        tint: PopopxIconTint = .neutral,
        stacked: Bool = false,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.value = value
        self.badge = systemImage.map { ($0, tint) }
        self.stacked = stacked
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceS) {
                if let badge {
                    PopopxIconBadge(systemName: badge.0, tint: badge.1)
                }
                if stacked {
                    // The title keeps the whole first line and the value sits under it, left-aligned:
                    // for a long title plus a long balance on a narrow screen, side-by-side split the
                    // title into one word per line ("Com- / pute / Credits / wallet").
                    VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                        Text(title)
                            .font(PopopxType.sectionHeader)
                            .foregroundStyle(PopopxPalette.label)
                            .fixedSize(horizontal: false, vertical: true)
                        if let value {
                            Text(value)
                                .font(PopopxType.meta)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .multilineTextAlignment(.leading)
                                .lineLimit(2)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    Spacer(minLength: PopopxMetrics.spaceXS)
                } else {
                    Text(title)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    Spacer(minLength: PopopxMetrics.spaceXS)
                    if let value {
                        // Two lines instead of an ellipsis: the value is a whole phrase ("0 Compute Credits",
                        // "Trial: 3 days left"), and lopping its tail off changes what it says. Wrapping also
                        // survives the accessibility text sizes where a single line cannot fit at any width.
                        Text(value)
                            .font(PopopxType.meta)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .multilineTextAlignment(.trailing)
                            .lineLimit(2)
                            .fixedSize(horizontal: false, vertical: true)
                            .layoutPriority(1)
                    }
                }
                Image(systemName: "chevron.right")
                    .font(PopopxType.microTag)
                    .imageScale(.medium)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(.vertical, PopopxMetrics.spaceXS)
            .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle())
    }
}

struct PopopxSegmentedControl<Selection: Hashable>: View {
    struct Option {
        let selection: Selection
        let title: String
    }

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private let options: [Option]
    private var title: (Selection) -> String
    @Binding private var selection: Selection
    private let identifier: String?

    /// Frames of the option labels in the row's coordinate space. A single pill is drawn behind the
    /// row at the selected option's frame; the old per-option pill used `matchedGeometryEffect` with no
    /// source in the whole app, so the selected state could render without a visible pill at all.
    @State private var segmentFrames: [Selection: CGRect] = [:]

    init(
        _ options: [Option],
        title: @escaping (Selection) -> String,
        selection: Binding<Selection>,
        identifier: String? = nil
    ) {
        self.options = options
        self.title = title
        self._selection = selection
        self.identifier = identifier
    }

    var body: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            ForEach(Array(options.enumerated()), id: \.element.selection) { index, option in
                Button {
                    // A tap always answers: re-tapping the current option is a legitimate "this one",
                    // and a silent control is exactly what makes the first option feel dead.
                    PopopxHaptics.selection()
                    if PopopxSegmentSelection.changed(from: selection, to: option.selection) {
                        selection = option.selection
                    }
                } label: {
                    Text(title(option.selection))
                        .font(PopopxType.emphasis)
                        .foregroundStyle(
                            selection == option.selection
                                ? PopopxPalette.onBrand
                                : PopopxPalette.labelSecondary
                        )
                        .lineLimit(1)
                        // Half a row at 393pt cannot fit the longest labels even at 13pt; shrinking to
                        // 80% keeps a whole word rather than cutting it ("Cabin · offline tex…").
                        .minimumScaleFactor(0.8)
                        .frame(maxWidth: .infinity, minHeight: PopopxMetrics.spaceXL)
                        .contentShape(Rectangle())
                        .background(
                            GeometryReader { proxy in
                                Color.clear.preference(
                                    key: PopopxSegmentFrameKey<Selection>.self,
                                    value: [option.selection: proxy.frame(in: .named(Self.coordinateSpace))]
                                )
                            }
                        )
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: nil))
                .accessibilityAddTraits(selection == option.selection ? .isSelected : [])
                // `isSelected` reads 1 for every element that carries a conditional trait on the iOS 27 simulator
                // (measured), so the selection also goes out as an accessibilityValue: the one channel UI tests can read.
                .accessibilityValue(selection == option.selection ? "1" : "0")
                .accessibilityIdentifier(identifier.map { "\($0).\(index)" } ?? "")
            }
        }
        .coordinateSpace(name: Self.coordinateSpace)
        .background(alignment: .topLeading) {
            if let frame = segmentFrames[selection] {
                RoundedRectangle(
                    cornerRadius: PopopxMetrics.radiusChip,
                    style: .continuous
                )
                .fill(PopopxPalette.brand)
                .frame(width: frame.width, height: frame.height)
                .offset(x: frame.minX, y: frame.minY)
                .allowsHitTesting(false)
            }
        }
        .onPreferenceChange(PopopxSegmentFrameKey<Selection>.self) { segmentFrames = $0 }
        .padding(PopopxMetrics.space2XS)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                .strokeBorder(PopopxPalette.labelHint, lineWidth: PopopxMetrics.divider)
        )
        .popopxAnimation(PopopxSpring.snappy, value: selection, reduceMotion: reduceMotion)
    }

    private static var coordinateSpace: String { "popopx.segment.frame" }
}

private struct PopopxSegmentFrameKey<Selection: Hashable>: PreferenceKey {
    static var defaultValue: [Selection: CGRect] { [:] }

    static func reduce(value: inout [Selection: CGRect], nextValue: () -> [Selection: CGRect]) {
        value.merge(nextValue(), uniquingKeysWith: { $1 })
    }
}

/// The pure half of "did this tap change the selection", kept apart from the view so the
/// first-option/current-option behaviour can be asserted without rendering.
enum PopopxSegmentSelection {
    static func changed<S: Equatable>(from current: S, to tapped: S) -> Bool {
        current != tapped
    }
}

// MARK: - Guidance

/// The prerequisite a feature needs before it can work, and the exact steps that turn it on.
///
/// This is a different thing from an error: every case here means the feature is fine and the
/// *device* is not set up yet, so the card may only offer a way to the setting - never a
/// "destroy/disable" action, and never a dead end that only says OK.
enum PopopxGuidanceKind: String, CaseIterable {
    case biometricsNotSetUp
    case biometricsLockedOut
    case devicePasscodeMissing
    case biometricsUnavailable
    case cameraAccess
    case calendarAccess
}

struct PopopxGuidanceModel: Equatable, Identifiable {
    let kind: PopopxGuidanceKind
    let title: String
    let message: String
    let actionTitle: String
    let symbol: String
    let opensSystemSettings: Bool

    var id: String { kind.rawValue }

    static func make(_ kind: PopopxGuidanceKind) -> PopopxGuidanceModel {
        let action = NSLocalizedString("Open Settings", comment: "guidance card action")
        switch kind {
        case .biometricsNotSetUp:
            return PopopxGuidanceModel(
                kind: kind,
                title: NSLocalizedString("Face ID or Touch ID is not set up", comment: "guidance card title"),
                message: NSLocalizedString("Top-secret messages open only after a biometric check. Turn on Face ID or Touch ID in Settings → Face ID & Passcode (Touch ID & Passcode on iPad), then try again.", comment: "guidance card message"),
                actionTitle: action,
                symbol: "faceid",
                opensSystemSettings: true
            )
        case .biometricsLockedOut:
            return PopopxGuidanceModel(
                kind: kind,
                title: NSLocalizedString("Face ID or Touch ID is locked", comment: "guidance card title"),
                message: NSLocalizedString("It locked after too many attempts. Unlock the device with its passcode once, or open Settings → Face ID & Passcode, then try again.", comment: "guidance card message"),
                actionTitle: action,
                symbol: "faceid",
                opensSystemSettings: true
            )
        case .devicePasscodeMissing:
            return PopopxGuidanceModel(
                kind: kind,
                title: NSLocalizedString("Set a device passcode first", comment: "guidance card title"),
                message: NSLocalizedString("Face ID and Touch ID need a device passcode. Set one in Settings → Face ID & Passcode, then try again.", comment: "guidance card message"),
                actionTitle: action,
                symbol: "key",
                opensSystemSettings: true
            )
        case .biometricsUnavailable:
            return PopopxGuidanceModel(
                kind: kind,
                title: NSLocalizedString("This device cannot do a biometric check", comment: "guidance card title"),
                message: NSLocalizedString("Top-secret messages open only with Face ID or Touch ID. This device does not offer one, so these messages cannot be opened here.", comment: "guidance card message"),
                actionTitle: action,
                symbol: "faceid",
                opensSystemSettings: true
            )
        case .cameraAccess:
            return PopopxGuidanceModel(
                kind: kind,
                title: NSLocalizedString("Camera access is off", comment: "guidance card title"),
                message: NSLocalizedString("The camera guard hides top-secret content when someone else looks. Allow Camera access in Settings. Without it, only screenshot and screen-recording detection runs.", comment: "guidance card message"),
                actionTitle: action,
                symbol: "camera",
                opensSystemSettings: true
            )
        case .calendarAccess:
            return PopopxGuidanceModel(
                kind: kind,
                title: NSLocalizedString("Calendar access is off", comment: "guidance card title"),
                message: NSLocalizedString("Allow Calendar access in Settings to add agreed times to your calendar. Nothing else on this card is affected.", comment: "guidance card message"),
                actionTitle: action,
                symbol: "calendar",
                opensSystemSettings: true
            )
        }
    }
}

/// One pending guidance card at a time, hosted by the root view.
///
/// A singleton rather than per-call-site `@State`: the trigger can be a row that the list
/// recycles a moment later (a chat bubble after a failed open), and a card owned by that row
/// would disappear together with it. Only the newest request is kept - two simultaneous
/// "turn on a setting" cards would be two different instructions on one screen.
///
/// Not `@MainActor`, same as `AlertManager`: SwiftUI already observes it on the main thread,
/// and every caller is a view or the main-actor window manager; the actor annotation would only
/// push a Swift 6 warning onto each nonisolated access for no runtime gain.
final class PopopxGuidanceCenter: ObservableObject {
    static let shared = PopopxGuidanceCenter()

    @Published private(set) var model: PopopxGuidanceModel?

    private init() {}

    func show(_ kind: PopopxGuidanceKind) {
        model = .make(kind)
    }

    func dismiss() {
        model = nil
    }

    func openSystemSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        // `DispatchQueue.main`, matching `ContentView.notificationAlert()`: `UIApplication` is
        // main-actor-isolated, and this class is deliberately not, so the hop is explicit.
        DispatchQueue.main.async {
            UIApplication.shared.open(url)
        }
    }

    func performPrimaryAction() {
        openSystemSettings()
        dismiss()
    }
}

struct PopopxGuidanceCard: View {
    let model: PopopxGuidanceModel
    let onAction: () -> Void
    let onDismiss: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                Image(systemName: model.symbol)
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.brand)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(model.title)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(model.message)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: PopopxMetrics.space2XS)
                Button(action: onDismiss) {
                    Image(systemName: "xmark")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: nil))
                .accessibilityLabel(NSLocalizedString("Cancel", comment: "guidance card dismiss"))
            }
            if model.opensSystemSettings {
                PopopxButton(model.actionTitle, systemImage: "gearshape") {
                    onAction()
                }
            }
        }
        .padding(PopopxMetrics.spaceM)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusSheet, style: .continuous),
            wash: PopopxPalette.brand
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("popopx.guidance.card")
    }

    @Environment(\.colorScheme) private var colorScheme
}

private struct PopopxGuidanceHost: ViewModifier {
    @ObservedObject private var center = PopopxGuidanceCenter.shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .overlay(alignment: .bottom) {
                if let model = center.model {
                    PopopxGuidanceCard(
                        model: model,
                        onAction: { center.performPrimaryAction() },
                        onDismiss: { center.dismiss() }
                    )
                    .padding(.horizontal, PopopxMetrics.gutter)
                    .padding(.bottom, PopopxMetrics.spaceS)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
                    .zIndex(1)
                }
            }
            .popopxAnimation(PopopxSpring.fluid, value: center.model, reduceMotion: reduceMotion)
    }
}

extension View {
    /// Mounts the one app-wide guidance slot. Applied at the root so a card survives
    /// the `List` cell that asked for it.
    func popopxGuidanceHost() -> some View {
        modifier(PopopxGuidanceHost())
    }
}

struct PopopxSliderRow: View {
    private let title: String
    @Binding private var value: Double
    private let range: ClosedRange<Double>
    private let step: Double?
    private let valueText: (Double) -> String

    init(
        _ title: String,
        value: Binding<Double>,
        in range: ClosedRange<Double>,
        step: Double? = nil,
        valueText: @escaping (Double) -> String = { String(Int($0)) }
    ) {
        self.title = title
        self._value = value
        self.range = range
        self.step = step
        self.valueText = valueText
    }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            HStack(alignment: .firstTextBaseline) {
                Text(title)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Spacer(minLength: PopopxMetrics.spaceXS)
                Text(valueText(value))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .accessibilityHidden(true)
            }
            if let step {
                Slider(value: $value, in: range, step: step)
            } else {
                Slider(value: $value, in: range)
            }
        }
        .padding(.vertical, PopopxMetrics.spaceXS)
        .tint(PopopxPalette.brand)
    }
}

// MARK: - Containers

/// Grouped card: 16pt corner radius, 16pt inner padding, shadow in light mode and a
/// 0.5pt highlight in dark. Section spacing between two of these is the outer
/// container's job (`PopopxMetrics.spaceL`), which keeps the card nesting-safe.
struct PopopxSectionCard<Content: View>: View {
    @Environment(\.colorScheme) private var colorScheme

    private let title: String?
    private let footnote: String?
    private let content: Content

    init(
        _ title: String? = nil,
        footnote: String? = nil,
        @ViewBuilder content: () -> Content
    ) {
        self.title = title
        self.footnote = footnote
        self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            if let title {
                Text(title)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                    .padding(.leading, PopopxMetrics.space2XS)
            }
            VStack(spacing: 0) { content }
                .padding(PopopxMetrics.spaceM)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
                .overlay(
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                        .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                )
                .popopxCardElevation(colorScheme: colorScheme)
            if let footnote {
                Text(footnote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .padding(.leading, PopopxMetrics.space2XS)
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }
}

/// The body of a sheet: drag indicator, title block, scrolling content and an
/// optional pinned action bar. Dismissal chrome is deliberately absent — the caller
/// owns it via `.presentationDragIndicator` and a toolbar, so no string lives here.
struct PopopxSheetContainer<Content: View, Footer: View>: View {
    @Environment(\.colorScheme) private var colorScheme

    private let title: String
    private let subtitle: String?
    private let content: Content
    private let footer: Footer

    init(
        _ title: String,
        subtitle: String? = nil,
        @ViewBuilder content: () -> Content,
        @ViewBuilder footer: () -> Footer
    ) {
        self.title = title
        self.subtitle = subtitle
        self.content = content()
        self.footer = footer()
    }

    var body: some View {
        VStack(spacing: 0) {
            Capsule()
                .fill(PopopxPalette.separator)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.space2XS)
                .padding(.top, PopopxMetrics.spaceXS)

            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(title)
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.label)
                if let subtitle {
                    Text(subtitle)
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceS)

            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                    content
                }
                .padding(.bottom, PopopxMetrics.space2XL)
            }
            .scrollDismissesKeyboard(.interactively)

            footer
        }
        .background {
            Color.clear.popopxGlass(
                .dome,
                in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusSheet, style: .continuous),
                wash: PopopxPalette.brand
            )
        }
        .clipShape(.rect(cornerRadius: PopopxMetrics.radiusSheet, style: .continuous))
    }
}

extension PopopxSheetContainer where Footer == EmptyView {
    init(
        _ title: String,
        subtitle: String? = nil,
        @ViewBuilder content: () -> Content
    ) {
        self.init(title, subtitle: subtitle, content: content, footer: { EmptyView() })
    }
}

// MARK: - Six-box one-time code

/// One native input under six drawn boxes. Paste of a whole string fills every box,
/// backspace removes one digit, and VoiceOver reads the code as a single value rather
/// than six unlabeled fields.
///
/// The binding is the single source of truth: the boxes render straight from it, so what
/// the owner sees and what any caller validates can never diverge. `masked` draws dots
/// instead of digits for secrets (a PIN — pair it with `contentType: nil`, because
/// `.oneTimeCode` would offer SMS codes above the keyboard).
struct PopopxOtpCodeField: View {
    @Binding private var code: String
    private let label: String
    private let length: Int
    private let masked: Bool
    private let contentType: UITextContentType?

    @FocusState private var focused: Bool

    init(
        _ label: String,
        code: Binding<String>,
        length: Int = 6,
        masked: Bool = false,
        contentType: UITextContentType? = .oneTimeCode
    ) {
        self.label = label
        self._code = code
        self.length = length
        self.masked = masked
        self.contentType = contentType
    }

    var body: some View {
        ZStack {
            TextField(
                "",
                text: Binding(
                    get: { code },
                    set: { raw in
                        let next = String(raw.filter(\.isNumber).prefix(length))
                        if next != code { code = next }
                    }
                )
            )
            .keyboardType(.numberPad)
            .textContentType(contentType)
            .textFieldStyle(.plain)
            .foregroundStyle(.clear)
            .tint(.clear)
            .focused($focused)
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
            // Invisible but still the hit target and the keyboard's owner: opacity 0 can
            // stop a UIKit-backed field from becoming first responder on some iOS builds.
            .opacity(0.02)
            .accessibilityLabel(Text(label))
            // A masked field must not have its digits read out; the filled count is the
            // only content-free fact VoiceOver gets (the unmasked case reads its own text).
            .accessibilityValue(masked ? Text(verbatim: "\(code.count)/\(length)") : Text(verbatim: code))

            HStack(spacing: PopopxMetrics.spaceXS) {
                ForEach(0..<length, id: \.self) { index in
                    box(at: index)
                }
            }
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
        .contentShape(Rectangle())
        .onTapGesture { focused = true }
    }

    private func box(at index: Int) -> some View {
        let characters = Array(code)
        let isNext = focused && index == min(characters.count, length - 1) && characters.count < length
        return Text(index < characters.count ? (masked ? "●" : String(characters[index])) : "")
            .font(PopopxType.title)
            .foregroundStyle(PopopxPalette.label)
            .frame(maxWidth: .infinity, minHeight: 56)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(
                        isNext ? PopopxPalette.brand : PopopxPalette.labelHint,
                        lineWidth: isNext ? PopopxMetrics.stroke * 2 : PopopxMetrics.divider
                    )
            )
    }
}

#if DEBUG
private struct PopopxControlsGallery: View {
    @State private var nickname = ""
    @State private var bio = ""
    @State private var meshEnabled = true
    @State private var readReceipts = false
    @State private var relayCount = 3.0
    @State private var filter = 0
    @State private var agreed = false
    @State private var transport = 0
    @State private var busy = false
    private let toast = PopopxToastModel()

    var body: some View {
        PopopxSheetContainer("第二阶段控件", subtitle: "PopopxControls") {
            PopopxSectionCard("输入") {
                PopopxTextField("昵称", prompt: "匿名昵称", text: $nickname, systemImage: "person")
                PopopxTextArea("简介", prompt: "一句话", text: $bio)
                    .padding(.top, PopopxMetrics.spaceS)
            }
            PopopxSectionCard("开关与选项") {
                PopopxToggleRow(
                    "厢语离线组网",
                    note: "无网络时经蓝牙中继，最多 7 跳",
                    systemImage: "antenna.radiowaves.left.and.right",
                    tint: .mesh,
                    isOn: $meshEnabled
                )
                PopopxDivider()
                PopopxToggleRow("已读回执", isOn: $readReceipts)
                PopopxDivider()
                PopopxCheckbox("我已了解离线消息会经过附近设备", isOn: $agreed)
                PopopxDivider()
                PopopxRadioRow("青绿 Mesh 优先", selected: transport == 0) { transport = 0 }
                PopopxRadioRow("靛紫 SMP 优先", selected: transport == 1) { transport = 1 }
            }
            PopopxSectionCard("分段与滑杆") {
                PopopxSegmentedControl(
                    [
                        .init(selection: 0, title: "全部"),
                        .init(selection: 1, title: "在线加密"),
                        .init(selection: 2, title: "厢语离线")
                    ],
                    title: { $0 == 0 ? "全部" : ($0 == 1 ? "在线加密" : "厢语离线") },
                    selection: $filter
                )
                PopopxSliderRow("中继跳数上限", value: $relayCount, in: 1...7, step: 1) { "\(Int($0)) 跳" }
            }
            PopopxSectionCard("按钮") {
                PopopxButton("保存", systemImage: "lock.shield.fill") {
                    try? await Task.sleep(for: .milliseconds(700))
                }
                PopopxButton("外部进行中", role: .secondary, isLoading: busy) {
                    busy = false
                }
                .padding(.top, PopopxMetrics.spaceS)
                PopopxButton("清除记录", systemImage: "exclamationmark.triangle.fill", role: .destructive, fullWidth: false) {
                    toast.show("已清除", kind: .danger)
                }
                .padding(.top, PopopxMetrics.spaceS)
            }
        } footer: {
            PopopxButton("完成") { }
                .padding(PopopxMetrics.spaceM)
        }
        .background(PopopxPalette.base)
        .popopxToast(toast)
    }
}

private struct PopopxDivider: View {
    var body: some View {
        Rectangle()
            .fill(PopopxPalette.separator)
            .frame(height: PopopxMetrics.divider)
            .padding(.vertical, PopopxMetrics.spaceXS)
    }
}

struct PopopxControlsGallery_Previews: PreviewProvider {
    static var previews: some View {
        PopopxControlsGallery()
    }
}
#endif
