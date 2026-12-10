//
//  PopopxHealthBriefIntent.swift
//  POPOPX (iOS)
//
//  The Shortcuts receiver. A personal automation — typically "every day at 08:00" — reads
//  yesterday's samples itself and passes the numbers here. HealthKit access exists only for the
//  user-run `SyncHealthDataIntent` next to this one: one read per invocation, no observer, no
//  background delivery, which is what keeps the App Store privacy story at "you trigger it".
//  The heavy lifting (validation, sealing, composing) lives in `PopopxHealthBriefCenter`; this
//  file is only the App Intents surface.
//

import AppIntents
import Foundation

/// Exposed as `Log Local Health Briefing` in the Shortcuts action list.
struct PopopxHealthBriefIntent: AppIntent {
    static let title: LocalizedStringResource = "Log Local Health Briefing"

    static let description = IntentDescription(
        "Seals a local morning health brief from values your Shortcut reads. Nothing is read in the background."
    )

    /// The brief is written in the background; nothing about it needs the app on screen. The one
    /// caveat — the sealed store needs the device unlocked — is surfaced in the failure dialog.
    static let openAppWhenRun = false

    /// Ranges mirror `PopopxHealthBriefInput`'s filters (the macro demands compile-time literals),
    /// so the Shortcuts UI flags an obviously broken mapping before it ever reaches the app.
    /// Values that still slip through are filtered field-by-field by the core.
    @Parameter(
        title: "Steps",
        description: "Yesterday's step count.",
        inclusiveRange: (0, 200_000)
    )
    var steps: Int?

    @Parameter(
        title: "Resting heart rate",
        description: "Resting heart rate in beats per minute.",
        inclusiveRange: (20, 220)
    )
    var restingHeartRate: Int?

    @Parameter(
        title: "Sleep minutes",
        description: "Total sleep in minutes — for 7 h 32 min pass 452.",
        inclusiveRange: (0, 1_440)
    )
    var sleepMinutes: Int?

    @Parameter(
        title: "Date",
        description: "The day the readings belong to, as yyyy-MM-dd. Defaults to today."
    )
    var dateString: String?

    static var parameterSummary: some ParameterSummary {
        Summary("Log a local health briefing")
    }

    init() {}

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let input = PopopxHealthBriefInput(
            steps: steps,
            restingHeartRate: restingHeartRate,
            sleepMinutes: sleepMinutes,
            dateString: dateString
        )
        do {
            let brief = try await PopopxHealthBriefCenter.shared.generate(input)
            return .result(dialog: IntentDialog(stringLiteral: brief.dialog))
        } catch PopopxHealthBriefError.noUsableValues {
            return .result(dialog: IntentDialog(stringLiteral: String(
                localized: "No usable readings — fill in at least one health value and run the action again."
            )))
        } catch {
            return .result(dialog: IntentDialog(stringLiteral: String(
                localized: "The brief could not be sealed. Unlock the phone once and try again."
            )))
        }
    }
}

/// Registers the actions with Siri and the Shortcuts gallery. Every phrase must contain the app
/// name placeholder — a Shortcuts requirement.
struct PopopxHealthShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: PopopxHealthBriefIntent(),
            phrases: [
                "Log a health briefing in \(.applicationName)",
                "Log my morning health brief in \(.applicationName)"
            ],
            shortTitle: "Log health briefing",
            systemImageName: "heart.text.square"
        )
        AppShortcut(
            intent: SyncHealthDataIntent(),
            phrases: [
                "Sync my health data in \(.applicationName)",
                "Sync health data to \(.applicationName)"
            ],
            shortTitle: "Sync health data",
            systemImageName: "heart.text.square.fill"
        )
    }
}
