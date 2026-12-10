//
//  PopopxLocalCalendarBridge.swift
//  POPOPX (iOS)
//
//  The calendar-assistant bridge: EventKit behind one gate-respecting wrapper, plus the
//  message→draft extractor and the two sheets (today's brief, draft confirmation).
//
//  Privacy contract, enforced structurally rather than by convention:
//  - Reads are numbers-only. `PopopxLocalCalendarBridge` turns `rawEvents` into
//    `PopopxEcoBusySlot`s through `PopopxCalendarPrivacy` in the same expression; a title,
//    location or note is never stored, named or handed to an assistant turn.
//  - Nothing is read unless the user's toggle is on AND the OS grant exists. Both checks run
//    before the first store call, so a disabled helper performs zero EventKit reads.
//  - Nothing is written except a `PopopxCalendarWrite` that `PopopxEcoConfirmGate.confirm`
//    returned — i.e. after the user tapped 「Add to Calendar」 on the draft sheet.
//

import EventKit
import SwiftUI

// MARK: - Copy

enum PopopxCalendarAssistantCopy {
    static let sectionTitle = NSLocalizedString("Calendar helper on this phone", comment: "calendar assistant toggle")
    static let sectionFooter = NSLocalizedString(
        "Reads busy hours on this phone only. Event titles, places and guests never leave the calendar.",
        comment: "calendar assistant privacy footer"
    )
    static let briefTitle = NSLocalizedString("Today's schedule brief", comment: "calendar assistant brief")
    static let busyFormat = NSLocalizedString("%@–%@ busy", comment: "calendar assistant busy window row")
    static let nothingBooked = NSLocalizedString("Nothing is booked today.", comment: "calendar assistant empty brief")
    static let noAccess = NSLocalizedString("Calendar access is not granted.", comment: "calendar assistant no grant")
    static let helperOff = NSLocalizedString("The calendar helper is off.", comment: "calendar assistant disabled")
    static let recognize = NSLocalizedString("Recognize schedule", comment: "calendar assistant menu action")
    static let addToCalendar = NSLocalizedString("Add to Calendar", comment: "calendar assistant confirm button")
    static let reviewDraft = NSLocalizedString(
        "Review the draft, then add it to your calendar.",
        comment: "calendar assistant draft sheet footer"
    )
    static let noTime = NSLocalizedString("No time was found in this message.", comment: "calendar assistant extraction miss")
    static let saveFailed = NSLocalizedString("The event could not be saved.", comment: "calendar assistant write failure")
    static let eventTitle = NSLocalizedString("Event title", comment: "calendar assistant form label")
    static let startTime = NSLocalizedString("Start time", comment: "calendar assistant form label")
    static let endTime = NSLocalizedString("End time", comment: "calendar assistant form label")
    static let eventLocation = NSLocalizedString("Event location", comment: "calendar assistant form label")
    static let eventNotes = NSLocalizedString("Event notes", comment: "calendar assistant form label")
    static let cancel = NSLocalizedString("Cancel", comment: "calendar assistant sheet dismissal")
}

// MARK: - Settings

/// The user's explicit switch, independent of every other assistant toggle. Default off; the
/// only writer is the Discover → Local AI engines panel, the only reader every gated path here.
enum PopopxCalendarAssistantSettings {
    static let enabledKey = "popopx.calendarAssistant.enabled"

    static func isEnabled(in defaults: UserDefaults = .standard) -> Bool {
        defaults.bool(forKey: enabledKey)
    }

    static func setEnabled(_ enabled: Bool, in defaults: UserDefaults = .standard) {
        defaults.set(enabled, forKey: enabledKey)
    }
}

// MARK: - Civil time

/// Absolute instants as local civil minutes since 1970-01-01, DST-aware — the same time base
/// `PopopxEcoFacts` and `PopopxEventKitCalendar` use, so a window that crosses a DST change
/// still lines up with the planner's integer arithmetic.
enum PopopxCalendarCivilTime {
    static func epochMinutes(_ date: Date, timeZone: TimeZone = .current) -> Int64 {
        popopxEcoFloorDiv(Int64(date.timeIntervalSince1970 + Double(timeZone.secondsFromGMT(for: date))), 60)
    }

    /// The inverse: guess with the offset at `now`, then re-read the offset at that guess.
    static func date(fromEpochMinutes minutes: Int64, timeZone: TimeZone = .current) -> Date {
        let rough = Double(minutes * 60) - Double(timeZone.secondsFromGMT())
        let guess = Date(timeIntervalSince1970: rough)
        let refined = Double(minutes * 60) - Double(timeZone.secondsFromGMT(for: guess))
        return Date(timeIntervalSince1970: refined)
    }

    static func startOfDay(epochMinutes minutes: Int64) -> Int64 {
        popopxEcoFloorDiv(minutes, popopxEcoMinutesPerDay) * popopxEcoMinutesPerDay
    }

    static func minuteText(_ minuteOfDay: Int) -> String {
        String(format: "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)
    }
}

// MARK: - EventKit behind the privacy boundary

/// EventKit behind the privacy boundary — the iOS `PopopxEcoCalendarAccess`.
@MainActor
final class PopopxEventKitCalendar: PopopxEcoCalendarAccess {
    private let store = EKEventStore()

    // MARK: Time base

    private func localEpochMinutes(_ instant: Date) -> Int64 {
        PopopxCalendarCivilTime.epochMinutes(instant)
    }

    private func date(fromLocalEpochMinutes minutes: Int64) -> Date {
        PopopxCalendarCivilTime.date(fromEpochMinutes: minutes)
    }

    // MARK: Reading

    /// The raw rows of the window. Titles, locations and notes exist only here and in `busySlots`, and
    /// this type is the only place in the app that reads them. Attendees are not read at all: `EKEvent`
    /// exposes them as `EKParticipant` objects whose only identifying strings are a name and a URL, and
    /// a free/busy answer needs neither, so the field stays empty rather than holding a value that could
    /// be printed. This also matches the Android projection, which omits the Attendees table entirely.
    func rawEvents(windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64) async -> [PopopxRawCalendarEvent] {
        guard permissionsGranted() else { return [] }
        return fetchEvents(windowStartEpochMinutes: windowStartEpochMinutes, windowEndEpochMinutes: windowEndEpochMinutes)
            .filter { $0.status != .canceled }
            .map { event in
                PopopxRawCalendarEvent(
                    startEpochMinutes: localEpochMinutes(event.startDate),
                    endEpochMinutes: localEpochMinutes(event.endDate),
                    title: event.title ?? "",
                    location: event.location ?? "",
                    attendees: [],
                    notes: event.notes ?? ""
                )
            }
    }

    /// The function the view layer actually calls: numbers in, numbers out, and the raw list dies with the
    /// scope. The events are an argument expression that is never named, which is what makes the
    /// desensitisation structural rather than a convention.
    func busySlots(windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64) async -> [PopopxEcoBusySlot] {
        PopopxCalendarPrivacy.busySlots(
            events: await rawEvents(windowStartEpochMinutes: windowStartEpochMinutes, windowEndEpochMinutes: windowEndEpochMinutes),
            windowStart: windowStartEpochMinutes,
            windowEnd: windowEndEpochMinutes
        )
    }

    func freeSlots(windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64, preferences: PopopxTimePreferences = .defaults) async -> [PopopxEcoBusySlot] {
        PopopxCalendarPrivacy.freeSlots(
            events: await rawEvents(windowStartEpochMinutes: windowStartEpochMinutes, windowEndEpochMinutes: windowEndEpochMinutes),
            windowStart: windowStartEpochMinutes,
            windowEnd: windowEndEpochMinutes,
            preferences: preferences
        )
    }

    private func fetchEvents(windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64) -> [EKEvent] {
        guard permissionsGranted() else { return [] }
        let start = date(fromLocalEpochMinutes: windowStartEpochMinutes)
        let end = date(fromLocalEpochMinutes: windowEndEpochMinutes)
        guard end > start else { return [] }
        return store.events(matching: store.predicateForEvents(withStart: start, end: end, calendars: nil))
    }

    /// The store id of the event the user's words point at. Ids are the only handle a write may use, so an
    /// unresolved reference means no card rather than a write against the wrong event.
    func resolveEventId(words: String, windowStartEpochMinutes: Int64, windowEndEpochMinutes: Int64) async -> String? {
        let needle = words.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !needle.isEmpty else { return nil }
        let candidates = fetchEvents(windowStartEpochMinutes: windowStartEpochMinutes, windowEndEpochMinutes: windowEndEpochMinutes)
            .filter { $0.status != .canceled }
        // Matched against the title only, and the title is dropped again on the way out: the caller keeps
        // an id, never a word.
        guard let hit = candidates.first(where: { ($0.title ?? "").lowercased().contains(needle) }) else { return nil }
        guard let identifier = hit.eventIdentifier, !identifier.isEmpty else { return nil }
        return identifier
    }

    // MARK: Writing

    /// Applies a confirmed change. Every path here is reached only from `PopopxEcoConfirmGate.confirm`, so
    /// the tap is what makes the difference between a card and an event.
    func apply(_ write: PopopxCalendarWrite) async -> Bool {
        guard permissionsGranted() else { return false }
        switch write {
        case let .insert(title, startEpochMinutes, endEpochMinutes, location, notes):
            guard let target = store.defaultCalendarForNewEvents else { return false }
            let event = EKEvent(eventStore: store)
            event.title = title
            event.startDate = date(fromLocalEpochMinutes: startEpochMinutes)
            event.endDate = date(fromLocalEpochMinutes: max(endEpochMinutes, startEpochMinutes + 1))
            let trimmedLocation = location.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmedLocation.isEmpty { event.location = trimmedLocation }
            let trimmedNotes = notes.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmedNotes.isEmpty { event.notes = trimmedNotes }
            event.calendar = target
            return (try? store.save(event, span: .thisEvent)) != nil

        case let .update(eventId, newStartEpochMinutes, durationMinutes):
            guard let event = store.event(withIdentifier: eventId) else { return false }
            let length = max(1, durationMinutes)
            event.startDate = date(fromLocalEpochMinutes: newStartEpochMinutes)
            event.endDate = date(fromLocalEpochMinutes: newStartEpochMinutes + Int64(length))
            return (try? store.save(event, span: .thisEvent)) != nil

        case let .delete(eventId):
            guard let event = store.event(withIdentifier: eventId) else { return false }
            return (try? store.remove(event, span: .thisEvent)) != nil
        }
    }

    /// The schedule feature's insert, with the reason attached. `apply(_:)` stays a Bool for the
    /// copilot; a card that says "calendar access is off" when the grant exists but the device has
    /// no default calendar would be lying, and the two causes need different sentences.
    func insertOutcome(title: String, startEpochMinutes: Int64, endEpochMinutes: Int64) -> PopopxCalendarInsertOutcome {
        let status = EKEventStore.authorizationStatus(for: .event)
        let granted = Self.grantProven || status == .fullAccess || status == .writeOnly
        if !granted {
            // `.denied` is the user's final answer; `.notDetermined` after an answered dialog is
            // the iOS 27 simulator's stale read of a grant that already exists. The write settles
            // it: it either lands, or reports not-authorized when the grant really is missing.
            guard status == .notDetermined else {
                return .permissionDenied
            }
            guard let target = store.defaultCalendarForNewEvents else {
                return .permissionDenied
            }
            return writeEvent(title: title, startEpochMinutes: startEpochMinutes, endEpochMinutes: endEpochMinutes, target: target)
        }
        guard let target = store.defaultCalendarForNewEvents else {
            return .noWritableCalendar
        }
        return writeEvent(title: title, startEpochMinutes: startEpochMinutes, endEpochMinutes: endEpochMinutes, target: target)
    }

    private func writeEvent(title: String, startEpochMinutes: Int64, endEpochMinutes: Int64, target: EKCalendar) -> PopopxCalendarInsertOutcome {
        let event = EKEvent(eventStore: store)
        event.title = title
        event.startDate = date(fromLocalEpochMinutes: startEpochMinutes)
        event.endDate = date(fromLocalEpochMinutes: max(endEpochMinutes, startEpochMinutes + 1))
        event.calendar = target
        do {
            try store.save(event, span: .thisEvent)
            Self.grantProven = true
            return .added
        } catch {
            let ns = error as NSError
            if ns.domain == EKErrorDomain, ns.code == EKError.eventStoreNotAuthorized.rawValue {
                return .permissionDenied
            }
            return .failed
        }
    }

    // MARK: Permission

    /// Whether EventKit will answer at all, right now.
    ///
    /// `authorizationStatus(for:)` is a class method (`EKEventStore.h:52`, `+ authorizationStatusForEntityType:`),
    /// so it is called on the type; going through the store instance is the one spelling that does not compile.
    /// That declaration carries no deprecation attribute in the iOS 27.2 SDK, which is why this line is silent —
    /// the deprecated API in this file is `requestAccessToEntityType:completion:`, and it stays behind
    /// `POPPX_EVENTKIT_LEGACY_ACCESS` below.
    /// Process-wide latch: once a grant has been proven (the request completed true, or a write
    /// only a grant allows succeeded), the class-level status read must stop vetoing it. On the
    /// iOS 27 simulator the status keeps answering `.notDetermined` for the whole life of the
    /// process after an in-app grant — the TCC row already says allowed — so a card that trusts
    /// only the status claims "calendar access is off" while the very same write would succeed.
    private static var grantProven = false

    func permissionsGranted() -> Bool {
        if Self.grantProven { return true }
        let status = EKEventStore.authorizationStatus(for: .event)
        return status == .fullAccess || status == .writeOnly
    }

    /// Asks for full access. iOS 17 is this target's floor (`IPHONEOS_DEPLOYMENT_TARGET = 17.0`), so
    /// `requestFullAccessToEvents` needs no `#available` branch — and adding the old
    /// `requestAccess(to:)` fallback as a runtime branch would not merely be dead code, it would fail the
    /// build's zero-warning rule, because that call is deprecated at this deployment target. It is
    /// therefore kept behind a compile-time switch that is off, so the fallback can be turned on only
    /// alongside a deliberate lowering of the target.
    func requestPermissions() async -> Bool {
        #if POPPX_EVENTKIT_LEGACY_ACCESS
        let legacy = await withCheckedContinuation { (box: CheckedContinuation<Bool, Never>) in
            store.requestAccess(to: .event) { granted, _ in box.resume(returning: granted) }
        }
        return legacy
        #else
        let granted = await withCheckedContinuation { (box: CheckedContinuation<Bool, Never>) in
            store.requestFullAccessToEvents { granted, _ in box.resume(returning: granted) }
        }
        if granted {
            Self.grantProven = true
            return true
        }
        return await reconcileGrantAfterRequest()
        #endif
    }

    /// The completion boolean can disagree with the stored grant: on the iOS 27 simulator the user does
    /// tap "Allow Full Access", TCC records the grant, and the completion still reports false — the
    /// schedule card then claims "calendar access is off" while the OS says otherwise. The status read
    /// is the source of truth; the wait exists only for the milliseconds TCC takes to commit, and a
    /// real denial (status already `.denied`) returns on the first check.
    private func reconcileGrantAfterRequest() async -> Bool {
        for _ in 0..<5 {
            if permissionsGranted() { return true }
            let status = EKEventStore.authorizationStatus(for: .event)
            guard status == .notDetermined else { return false }
            try? await Task.sleep(nanoseconds: 40_000_000)
        }
        return permissionsGranted()
    }
}

// MARK: - Busy window

/// One busy interval of the current day, minutes only — what the brief sheet lists and what the
/// prompt line renders. No store identity, no title, no place.
struct PopopxCalendarBusyWindow: Identifiable, Equatable, Sendable {
    let startEpochMinutes: Int64
    let endEpochMinutes: Int64

    var id: Int64 { startEpochMinutes }

    var startMinuteOfDay: Int {
        Int(popopxEcoFloorMod(startEpochMinutes, popopxEcoMinutesPerDay))
    }

    /// A window that runs to midnight ends at 1440 ("24:00"), not 00:00 — the row reads as a range.
    var endMinuteOfDay: Int {
        let mod = Int(popopxEcoFloorMod(endEpochMinutes, popopxEcoMinutesPerDay))
        return mod == 0 && endEpochMinutes > startEpochMinutes ? Int(popopxEcoMinutesPerDay) : mod
    }

    var startText: String { PopopxCalendarCivilTime.minuteText(startMinuteOfDay) }
    var endText: String { PopopxCalendarCivilTime.minuteText(endMinuteOfDay) }
    var rangeText: String { "\(startText)–\(endText)" }
}

// MARK: - Bridge

/// The only object the calendar-assistant UI talks to. Every read is gated twice — the user's
/// toggle and the OS grant — *before* the first EventKit call, so "off" means zero reads, not
/// reads that get discarded.
@MainActor
final class PopopxLocalCalendarBridge {
    static let shared = PopopxLocalCalendarBridge()

    let calendar: PopopxEcoCalendarAccess
    private let defaults: UserDefaults

    init(calendar: PopopxEcoCalendarAccess? = nil, defaults: UserDefaults = .standard) {
        self.calendar = calendar ?? PopopxEventKitCalendar()
        self.defaults = defaults
    }

    var isEnabled: Bool { PopopxCalendarAssistantSettings.isEnabled(in: defaults) }

    func setEnabled(_ enabled: Bool) {
        PopopxCalendarAssistantSettings.setEnabled(enabled, in: defaults)
    }

    var permissionsGranted: Bool { calendar.permissionsGranted() }

    func requestPermissions() async -> Bool {
        await calendar.requestPermissions()
    }

    /// Today's busy windows in local civil minutes. Nil — and the store is never touched — when
    /// the toggle is off or the grant is missing.
    func todayBusyWindows(now: Date = Date()) async -> [PopopxCalendarBusyWindow]? {
        guard isEnabled, calendar.permissionsGranted() else { return nil }
        let dayStart = PopopxCalendarCivilTime.startOfDay(epochMinutes: PopopxCalendarCivilTime.epochMinutes(now))
        let dayEnd = dayStart + popopxEcoMinutesPerDay
        let events = await calendar.rawEvents(windowStartEpochMinutes: dayStart, windowEndEpochMinutes: dayEnd)
        return PopopxCalendarPrivacy.busySlots(events: events, windowStart: dayStart, windowEnd: dayEnd)
            .map { PopopxCalendarBusyWindow(startEpochMinutes: $0.startEpochMinutes, endEpochMinutes: $0.endEpochMinutes) }
    }

    /// One line for the reply composers (Auto-Reply drafts and the whisper bar's suggestions).
    /// Times only, in the message language's own numerals; nil when the helper is off or the
    /// grant is missing, so a disabled helper never changes a prompt.
    func schedulePromptContext(now: Date = Date()) async -> String? {
        guard let windows = await todayBusyWindows(now: now) else { return nil }
        guard !windows.isEmpty else {
            return "No busy blocks are booked on the owner's calendar for the rest of today."
        }
        let ranges = windows.map(\.rangeText).joined(separator: ", ")
        return "The owner's calendar is already busy \(ranges) today (local time). If the contact proposes a time inside a busy block, do not accept it; offer a nearby time outside those blocks instead."
    }

    /// Applies a write only if `PopopxEcoConfirmGate.confirm` returned it — the gate is the one
    /// producer; this method exists so the sheet does not own an `EKEventStore`.
    func apply(_ write: PopopxCalendarWrite) async -> Bool {
        guard isEnabled else { return false }
        return await calendar.apply(write)
    }
}

// MARK: - Draft

/// A structured draft extracted from a message, before the person confirms it. The sheet edits a
/// copy of this; nothing here reaches EventKit directly.
struct PopopxCalendarDraft: Identifiable, Equatable {
    enum Source: Equatable, Sendable {
        case assistant
        case rules
    }

    let id = UUID()
    var title: String
    var startEpochMinutes: Int64
    var endEpochMinutes: Int64
    var location: String = ""
    var notes: String = ""
    var source: Source
}

// MARK: - Extractor

/// Pulls one calendar draft out of a message: the on-device model first (MNN / Apple, through the
/// local router — never the network), then a deterministic rules pass when no model answers or
/// its JSON does not validate. Both paths end in the same draft shape and both are pure.
enum PopopxCalendarDraftExtractor {
    typealias Completer = (PopopxLocalAICompletion) async -> String?

    static func extract(from text: String, now: Date = Date(), complete: Completer? = nil) async -> PopopxCalendarDraft? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        let nowMinutes = PopopxCalendarCivilTime.epochMinutes(now)
        let dayStart = PopopxCalendarCivilTime.startOfDay(epochMinutes: nowMinutes)
        let minuteOfDay = Int(nowMinutes - dayStart)

        let completer = complete ?? { completion in
            await PopopxLocalAIRouter.shared.complete(completion)?.text
        }
        if let reply = await completer(
            PopopxLocalAICompletion(
                prompt: prompt(message: trimmed, dayStart: dayStart, minuteOfDay: minuteOfDay),
                maxTokens: 200
            )
        ), let draft = draft(fromJSON: reply, dayStart: dayStart) {
            return draft
        }
        return rulesDraft(from: trimmed, dayStart: dayStart, minuteOfDay: minuteOfDay)
    }

    /// The extraction prompt. One turn, JSON out — the parse below is strict, and anything less
    /// than a valid shape falls through to the rules pass.
    static func prompt(message: String, dayStart: Int64, minuteOfDay: Int) -> String {
        let today = PopopxEcoDateTime.fromEpochMinutes(dayStart).date.iso()
        let clock = PopopxCalendarCivilTime.minuteText(minuteOfDay)
        return [
            "Extract one calendar event from the message below.",
            "Reply with ONLY minified JSON, no prose, in exactly this shape:",
            #"{"title":"...","start":"YYYY-MM-DDTHH:mm","end":"YYYY-MM-DDTHH:mm","location":"...","notes":"..."}"#,
            "Rules: today is \(today) and the owner's local clock reads \(clock); resolve relative words (今天/明天/后天, today/tomorrow) against today; default duration is 60 minutes; location and notes may be empty strings; keep the title in the message's own language.",
            "Message: \(message)",
        ].joined(separator: "\n")
    }

    /// Strict JSON → draft. The window sanity check keeps a hallucinated year out of the form:
    /// the event must start between today and today+8 days.
    static func draft(fromJSON raw: String, dayStart: Int64) -> PopopxCalendarDraft? {
        guard let open = raw.firstIndex(of: "{"),
              let close = raw.lastIndex(of: "}"),
              open < close,
              let data = String(raw[open...close]).data(using: .utf8),
              let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let start = (object["start"] as? String).flatMap(PopopxEcoDateTime.parse)
        else { return nil }
        let title = ((object["title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { return nil }
        let end = (object["end"] as? String).flatMap(PopopxEcoDateTime.parse) ?? start.plusMinutes(60)
        guard end.epochMinutes > start.epochMinutes else { return nil }
        let horizon = dayStart + 8 * popopxEcoMinutesPerDay
        guard start.epochMinutes >= dayStart, start.epochMinutes < horizon else { return nil }
        return PopopxCalendarDraft(
            title: String(title.prefix(120)),
            startEpochMinutes: start.epochMinutes,
            endEpochMinutes: min(end.epochMinutes, start.epochMinutes + 24 * 60),
            location: String(((object["location"] as? String) ?? "").prefix(80)),
            notes: String(((object["notes"] as? String) ?? "").prefix(500)),
            source: .assistant
        )
    }

    // MARK: Rules pass

    /// The deterministic fallback: a day word, a clock time and an optional duration. If no clock
    /// time is present the message is not a scheduling request worth a card, so the answer is nil.
    static func rulesDraft(from text: String, dayStart: Int64, minuteOfDay: Int) -> PopopxCalendarDraft? {
        guard let (hour, minute, matched) = firstClockTime(in: text) else { return nil }

        var dayOffset: Int64 = 0
        if text.contains("后天") {
            dayOffset = 2
        } else if text.contains("明天") || text.lowercased().contains("tomorrow") {
            dayOffset = 1
        }

        var hour24 = hour
        if text.contains("下午") || text.contains("晚上") || text.contains("傍晚") || text.lowercased().contains("pm") {
            if hour24 < 12 { hour24 += 12 }
        }
        if text.contains("中午"), hour24 < 11 { hour24 += 12 }
        guard hour24 <= 23, minute <= 59 else { return nil }

        var start = dayStart + dayOffset * popopxEcoMinutesPerDay + Int64(hour24 * 60 + minute)
        // A bare clock time that already passed today means tomorrow — never a card in the past.
        if start <= dayStart + Int64(minuteOfDay) { start += popopxEcoMinutesPerDay }

        let duration = durationMinutes(in: text)
        let title = cleanedTitle(from: text, removing: matched)
        return PopopxCalendarDraft(
            title: title,
            startEpochMinutes: start,
            endEpochMinutes: start + Int64(duration),
            location: locationHint(in: text),
            notes: String(text.prefix(500)),
            source: .rules
        )
    }

    private static let clockPattern = try? NSRegularExpression(pattern: #"(\d{1,2})\s*(?:[:：点时])\s*(\d{1,2})?"#)

    /// First `H:mm`, `H点` or `H点mm` in the text. Returns hour, minute, and the matched substring
    /// so the title cleanup can remove it.
    static func firstClockTime(in text: String) -> (hour: Int, minute: Int, matched: String)? {
        guard let pattern = clockPattern else { return nil }
        let range = NSRange(text.startIndex..., in: text)
        guard let match = pattern.firstMatch(in: text, range: range),
              let hourRange = Range(match.range(at: 1), in: text),
              let hour = Int(text[hourRange])
        else { return nil }
        var minute = 0
        if match.range(at: 2).location != NSNotFound, let minuteRange = Range(match.range(at: 2), in: text) {
            minute = Int(text[minuteRange]) ?? 0
        } else if let matchedRange = Range(match.range, in: text),
                  text[matchedRange.upperBound...].hasPrefix("半") {
            minute = 30
        }
        guard hour <= 23, minute <= 59, let matchedRange = Range(match.range, in: text) else { return nil }
        return (hour, minute, String(text[matchedRange]))
    }

    private static let durationHourPattern = try? NSRegularExpression(pattern: #"(\d+)\s*个?\s*小时"#)
    private static let durationMinutePattern = try? NSRegularExpression(pattern: #"(\d+)\s*分钟"#)

    static func durationMinutes(in text: String) -> Int {
        if text.contains("一个半小时") || text.contains("一个小时半") { return 90 }
        if text.contains("半小时") { return 30 }
        let range = NSRange(text.startIndex..., in: text)
        if let pattern = durationHourPattern,
           let match = pattern.firstMatch(in: text, range: range),
           let numberRange = Range(match.range(at: 1), in: text),
           let hours = Int(text[numberRange]), hours > 0, hours <= 12 {
            return hours * 60
        }
        if let pattern = durationMinutePattern,
           let match = pattern.firstMatch(in: text, range: range),
           let numberRange = Range(match.range(at: 1), in: text),
           let minutes = Int(text[numberRange]), minutes > 0 {
            return minutes
        }
        return 60
    }

    private static let fillerWords = [
        "今天", "明天", "后天", "今日", "上午", "下午", "晚上", "傍晚", "中午", "早上",
        "today", "tomorrow", "tonight", "morning", "afternoon", "evening",
        "一个半小时", "一个小时半", "半小时",
    ]

    /// The user's own words minus the scheduling scaffolding. Falls back to the raw prefix so an
    /// emptied title never becomes an empty event.
    static func cleanedTitle(from text: String, removing matched: String) -> String {
        var title = text
        for word in fillerWords + [matched] {
            title = title.replacingOccurrences(of: word, with: " ")
        }
        title = title
            .trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: "，,。.！!？?、")))
        if let minute = durationMinutePattern,
           let hit = minute.firstMatch(in: title, range: NSRange(title.startIndex..., in: title)),
           let hitRange = Range(hit.range, in: title) {
            title.removeSubrange(hitRange)
        }
        if let hour = durationHourPattern,
           let hit = hour.firstMatch(in: title, range: NSRange(title.startIndex..., in: title)),
           let hitRange = Range(hit.range, in: title) {
            title.removeSubrange(hitRange)
        }
        title = title.trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: "，,。.！!？?、")))
        if title.isEmpty {
            title = String(text.prefix(20))
        }
        return String(title.prefix(60))
    }

    private static let locationPattern = try? NSRegularExpression(
        pattern: #"在\s*([^，,。.！!？?]{1,16}?)(?:开会|喝茶|吃饭|喝咖啡|见面|碰头|见|[，,。.！!？?]|$)"#
    )

    static func locationHint(in text: String) -> String {
        guard let pattern = locationPattern,
              let match = pattern.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              let range = Range(match.range(at: 1), in: text)
        else { return "" }
        let hint = text[range].trimmingCharacters(in: .whitespacesAndNewlines)
        return String(hint.prefix(80))
    }
}

// MARK: - Today's brief sheet

/// 「今日日程简报」 — today's busy windows as time ranges, and nothing else. The three empty
/// states are distinct on purpose: off, no grant, and genuinely nothing booked.
struct PopopxCalendarBriefSheet: View {
    @Environment(\.dismiss) private var dismiss

    private enum LoadState: Equatable {
        case off
        case noAccess
        case windows([PopopxCalendarBusyWindow])
    }

    @State private var state: LoadState = .off
    @State private var requesting = false

    var body: some View {
        NavigationStack {
            List {
                switch state {
                case .off:
                    Text(PopopxCalendarAssistantCopy.helperOff)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                case .noAccess:
                    Text(PopopxCalendarAssistantCopy.noAccess)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    Button {
                        Task { await requestAccess() }
                    } label: {
                        Text(NSLocalizedString("Allow calendar access", comment: "copilot permission button"))
                    }
                    .disabled(requesting)
                case let .windows(windows):
                    if windows.isEmpty {
                        Text(PopopxCalendarAssistantCopy.nothingBooked)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    } else {
                        ForEach(windows) { window in
                            Text(String(format: PopopxCalendarAssistantCopy.busyFormat, window.startText, window.endText))
                                .font(PopopxType.secondary)
                                .foregroundStyle(PopopxPalette.label)
                        }
                    }
                }
            }
            .navigationTitle(PopopxCalendarAssistantCopy.briefTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(PopopxCalendarAssistantCopy.cancel) { dismiss() }
                }
            }
        }
        .task { await reload() }
    }

    private func reload() async {
        let bridge = PopopxLocalCalendarBridge.shared
        guard bridge.isEnabled else {
            state = .off
            return
        }
        guard bridge.permissionsGranted else {
            state = .noAccess
            return
        }
        state = .windows(await bridge.todayBusyWindows() ?? [])
    }

    private func requestAccess() async {
        requesting = true
        _ = await PopopxLocalCalendarBridge.shared.requestPermissions()
        requesting = false
        await reload()
    }
}

// MARK: - Draft confirmation sheet

/// 「识别日程」's confirmation form: every field the person saw is editable, and the only button
/// that writes is 「Add to Calendar」. The write itself is the return value of
/// `PopopxEcoConfirmGate.confirm` — a form dismissal without that tap produces nothing.
struct PopopxCalendarDraftSheet: View {
    let draft: PopopxCalendarDraft
    var onFinished: (Bool) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var title: String
    @State private var start: Date
    @State private var end: Date
    @State private var location: String
    @State private var notes: String
    @State private var saving = false
    @State private var saveFailed = false

    init(draft: PopopxCalendarDraft, onFinished: @escaping (Bool) -> Void = { _ in }) {
        self.draft = draft
        self.onFinished = onFinished
        _title = State(initialValue: draft.title)
        _start = State(initialValue: PopopxCalendarCivilTime.date(fromEpochMinutes: draft.startEpochMinutes))
        _end = State(initialValue: PopopxCalendarCivilTime.date(fromEpochMinutes: draft.endEpochMinutes))
        _location = State(initialValue: draft.location)
        _notes = State(initialValue: draft.notes)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(PopopxCalendarAssistantCopy.reviewDraft)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
                Section {
                    TextField(PopopxCalendarAssistantCopy.eventTitle, text: $title)
                    DatePicker(
                        PopopxCalendarAssistantCopy.startTime,
                        selection: $start,
                        displayedComponents: [.date, .hourAndMinute]
                    )
                    DatePicker(
                        PopopxCalendarAssistantCopy.endTime,
                        selection: $end,
                        displayedComponents: [.date, .hourAndMinute]
                    )
                    TextField(PopopxCalendarAssistantCopy.eventLocation, text: $location)
                }
                Section {
                    TextField(PopopxCalendarAssistantCopy.eventNotes, text: $notes, axis: .vertical)
                        .lineLimit(3...6)
                }
                if saveFailed {
                    Section {
                        Text(PopopxCalendarAssistantCopy.saveFailed)
                            .foregroundStyle(PopopxPalette.danger)
                    }
                }
                Section {
                    Button {
                        Task { await add() }
                    } label: {
                        HStack {
                            Spacer()
                            if saving {
                                ProgressView()
                            } else {
                                Text(PopopxCalendarAssistantCopy.addToCalendar)
                                    .font(PopopxType.emphasis)
                            }
                            Spacer()
                        }
                    }
                    .disabled(saving || title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || end <= start)
                }
            }
            .navigationTitle(PopopxCalendarAssistantCopy.recognize)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(PopopxCalendarAssistantCopy.cancel) { dismiss() }
                }
            }
        }
    }

    private func add() async {
        saving = true
        saveFailed = false
        let startMinutes = PopopxCalendarCivilTime.epochMinutes(start)
        let endMinutes = PopopxCalendarCivilTime.epochMinutes(end)
        guard endMinutes > startMinutes else {
            saving = false
            saveFailed = true
            return
        }
        let proposal = PopopxEcoProposal.create(
            title: title.trimmingCharacters(in: .whitespacesAndNewlines),
            start: PopopxEcoDateTime.fromEpochMinutes(startMinutes),
            end: PopopxEcoDateTime.fromEpochMinutes(endMinutes),
            location: location.trimmingCharacters(in: .whitespacesAndNewlines),
            notes: notes.trimmingCharacters(in: .whitespacesAndNewlines)
        )
        let gate = PopopxEcoConfirmGate()
        let nowMinutes = PopopxCalendarCivilTime.epochMinutes(Date())
        let pending = gate.propose(proposal, nowEpochMinutes: nowMinutes)
        guard let write = gate.confirm(id: pending.id, nowEpochMinutes: nowMinutes) else {
            saving = false
            return
        }
        let ok = await PopopxLocalCalendarBridge.shared.apply(write)
        saving = false
        onFinished(ok)
        if ok {
            dismiss()
        } else {
            saveFailed = true
        }
    }
}
