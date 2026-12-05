// POPOPX desktop CalendarHelper.
//
// EventKit behind a process boundary: the JVM cannot call EventKit, so this helper owns the one
// EKEventStore and answers JSON lines on stdout. It mirrors the iOS implementation
// (`Shared/Features/ChatRoom/PopopxInputBar.swift:1381-1620`): the same local-epoch-minute time base,
// the same cancelled-event filter, the same resolve-by-title, and the same four-way insert outcome.
//
// Protocol.
//   stdin:  {"cmd":"status"}                                  -> {"ev":"status","granted":bool}
//           {"cmd":"request","id":1}                          -> {"ev":"reply","id":1,"granted":bool}
//           {"cmd":"list","id":2,"start":m,"end":m}           -> {"ev":"reply","id":2,"ok":true,
//                                                                "events":[{"id","start","end","title","location","notes"}]}
//           {"cmd":"insert","id":3,"title":t,"start":m,"end":m}
//                                                             -> {"ev":"reply","id":3,"ok":bool,
//                                                                "outcome":"added"|"permissionDenied"|"noWritableCalendar"|"failed"}
//           {"cmd":"update","id":4,"event":id,"start":m,"duration":min}
//           {"cmd":"delete","id":5,"event":id}
//           {"cmd":"quit"}
//   stdout: one JSON object per line, flushed.
//   A request id is an Int64 chosen by the JVM; replies carry it back unchanged so one reader thread
//   can serve interleaved requests.
//
// Like BleHelper, every EventKit call hops to the main queue, and the process parks on RunLoop.main.

import EventKit
import Foundation

private let store = EKEventStore()
private var grantProven = false

private func emit(_ object: [String: Any]) {
  guard JSONSerialization.isValidJSONObject(object),
        let data = try? JSONSerialization.data(withJSONObject: object),
        var line = String(data: data, encoding: .utf8) else { return }
  line += "\n"
  FileHandle.standardOutput.write(line.data(using: .utf8)!)
  fflush(stdout)
}

/// Floor division, so minutes before 1970 do not round toward zero and break the parity with iOS'
/// `popopxEcoFloorDiv`.
private func floorDiv(_ a: Int64, _ b: Int64) -> Int64 {
  if a >= 0 { return a / b }
  return -((-a + b - 1) / b)
}

/// An absolute instant as local civil minutes since 1970, using the offset in force on that date so a
/// window crossing a DST change still lines up with the shared planner.
private func localEpochMinutes(_ instant: Date) -> Int64 {
  let shifted = instant.timeIntervalSince1970 + Double(TimeZone.current.secondsFromGMT(for: instant))
  return floorDiv(Int64(shifted), 60)
}

/// The inverse, with one refinement pass: the offset needed depends on the instant being produced.
private func date(fromLocalEpochMinutes minutes: Int64) -> Date {
  let rough = Double(minutes * 60) - Double(TimeZone.current.secondsFromGMT())
  let guess = Date(timeIntervalSince1970: rough)
  let refined = Double(minutes * 60) - Double(TimeZone.current.secondsFromGMT(for: guess))
  return Date(timeIntervalSince1970: refined)
}

private func granted() -> Bool {
  if grantProven { return true }
  let status = EKEventStore.authorizationStatus(for: .event)
  if #available(macOS 14.0, *) {
    return status == .fullAccess || status == .writeOnly
  }
  return false
}

private func fetchEvents(startMinutes: Int64, endMinutes: Int64) -> [EKEvent] {
  guard granted() else { return [] }
  let start = date(fromLocalEpochMinutes: startMinutes)
  let end = date(fromLocalEpochMinutes: endMinutes)
  guard end > start else { return [] }
  return store.events(matching: store.predicateForEvents(withStart: start, end: end, calendars: nil))
    .filter { $0.status != .canceled }
}

private func eventRows(startMinutes: Int64, endMinutes: Int64) -> [[String: Any]] {
  fetchEvents(startMinutes: startMinutes, endMinutes: endMinutes).map { event in
    [
      "id": event.eventIdentifier ?? "",
      "start": localEpochMinutes(event.startDate),
      "end": localEpochMinutes(event.endDate),
      "title": event.title ?? "",
      "location": event.location ?? "",
      "notes": event.notes ?? "",
    ]
  }
}

private func insertOutcome(title: String, startMinutes: Int64, endMinutes: Int64) -> String {
  let status = EKEventStore.authorizationStatus(for: .event)
  let hasGrant: Bool
  if #available(macOS 14.0, *) {
    hasGrant = grantProven || status == .fullAccess || status == .writeOnly
  } else {
    hasGrant = grantProven
  }
  // `.notDetermined` after an answered dialog is a stale status read; the write settles it. A real
  // denial is final and never reaches the write.
  if !hasGrant && status != .notDetermined { return "permissionDenied" }
  guard let target = store.defaultCalendarForNewEvents else {
    return hasGrant ? "noWritableCalendar" : "permissionDenied"
  }
  let event = EKEvent(eventStore: store)
  event.title = title
  event.startDate = date(fromLocalEpochMinutes: startMinutes)
  event.endDate = date(fromLocalEpochMinutes: max(endMinutes, startMinutes + 1))
  event.calendar = target
  do {
    try store.save(event, span: .thisEvent)
    grantProven = true
    return "added"
  } catch {
    let ns = error as NSError
    if ns.domain == EKErrorDomain, ns.code == EKError.eventStoreNotAuthorized.rawValue {
      return "permissionDenied"
    }
    return "failed"
  }
}

private func updateEvent(eventID: String, startMinutes: Int64, durationMinutes: Int64) -> String {
  guard granted() else { return "permissionDenied" }
  guard let event = store.event(withIdentifier: eventID) else { return "failed" }
  let length = max(1, durationMinutes)
  event.startDate = date(fromLocalEpochMinutes: startMinutes)
  event.endDate = date(fromLocalEpochMinutes: startMinutes + length)
  do {
    try store.save(event, span: .thisEvent)
    return "added"
  } catch {
    return "failed"
  }
}

private func deleteEvent(eventID: String) -> String {
  guard granted() else { return "permissionDenied" }
  guard let event = store.event(withIdentifier: eventID) else { return "failed" }
  do {
    try store.remove(event, span: .thisEvent)
    return "added"
  } catch {
    return "failed"
  }
}

private func reply(_ id: Int64, fields: [String: Any]) {
  var object = fields
  object["ev"] = "reply"
  object["id"] = id
  emit(object)
}

private func requestAccess(id: Int64) {
  if #available(macOS 14.0, *) {
    store.requestFullAccessToEvents { wasGranted, _ in
      DispatchQueue.main.async {
        if wasGranted { grantProven = true }
        reconcileGrant(id: id, attempt: 0)
      }
    }
  } else {
    reply(id, fields: ["ok": false, "granted": false])
  }
}

/// The completion boolean and the stored grant can disagree for a few milliseconds; the status read is
/// the source of truth, and a real denial returns on the first check.
private func reconcileGrant(id: Int64, attempt: Int) {
  if granted() {
    grantProven = true
    emit(["ev": "status", "granted": true])
    reply(id, fields: ["ok": true, "granted": true])
    return
  }
  let status = EKEventStore.authorizationStatus(for: .event)
  guard status == .notDetermined, attempt < 5 else {
    reply(id, fields: ["ok": false, "granted": false])
    return
  }
  DispatchQueue.main.asyncAfter(deadline: .now() + 0.04) {
    reconcileGrant(id: id, attempt: attempt + 1)
  }
}

private func handle(_ object: [String: Any]) {
  guard let command = object["cmd"] as? String else { return }
  let id = (object["id"] as? NSNumber)?.int64Value ?? 0
  switch command {
  case "status":
    emit(["ev": "status", "granted": granted()])
  case "request":
    requestAccess(id: id)
  case "list":
    let start = (object["start"] as? NSNumber)?.int64Value ?? 0
    let end = (object["end"] as? NSNumber)?.int64Value ?? 0
    reply(id, fields: ["ok": true, "events": eventRows(startMinutes: start, endMinutes: end)])
  case "insert":
    let start = (object["start"] as? NSNumber)?.int64Value ?? 0
    let end = (object["end"] as? NSNumber)?.int64Value ?? 0
    let title = object["title"] as? String ?? ""
    let outcome = insertOutcome(title: title, startMinutes: start, endMinutes: end)
    if outcome == "added" { emit(["ev": "status", "granted": true]) }
    reply(id, fields: ["ok": outcome == "added", "outcome": outcome])
  case "update":
    let start = (object["start"] as? NSNumber)?.int64Value ?? 0
    let duration = (object["duration"] as? NSNumber)?.int64Value ?? 1
    let event = object["event"] as? String ?? ""
    let outcome = updateEvent(eventID: event, startMinutes: start, durationMinutes: duration)
    reply(id, fields: ["ok": outcome == "added", "outcome": outcome])
  case "delete":
    let event = object["event"] as? String ?? ""
    let outcome = deleteEvent(eventID: event)
    reply(id, fields: ["ok": outcome == "added", "outcome": outcome])
  case "quit":
    exit(0)
  default:
    reply(id, fields: ["ok": false, "outcome": "failed"])
  }
}

// Startup status, so the JVM's first `permissionsGranted()` read has an answer without a round trip.
emit(["ev": "status", "granted": granted()])

// Commands are read on a background thread and executed on the main queue: EKEventStore is not
// thread-safe, and the request completion handlers need a live main run loop.
DispatchQueue.global(qos: .userInitiated).async {
  while let line = readLine(strippingNewline: true) {
    if line.isEmpty { continue }
    guard let data = line.data(using: .utf8),
          let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { continue }
    DispatchQueue.main.async { handle(object) }
  }
  exit(0)
}

RunLoop.main.run()
