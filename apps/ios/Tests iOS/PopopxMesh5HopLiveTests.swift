import XCTest

@MainActor
final class PopopxMesh5HopLiveTests: XCTestCase {
    private let app = XCUIApplication()
    /// Set from the spec: the full hierarchy text is the expensive half of a dump, and the JSON summary
    /// plus the screenshot are what a verdict is read from.
    private var textDump = false
    private var mailbox: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("popopx_e2e/live", isDirectory: true)
    }

    private func ensureMailbox() {
        try? FileManager.default.createDirectory(at: mailbox, withIntermediateDirectories: true)
    }

    private func writeText(_ name: String, _ text: String) {
        ensureMailbox()
        try? text.write(to: mailbox.appendingPathComponent(name), atomically: true, encoding: .utf8)
    }

    private func writeData(_ name: String, _ data: Data) {
        ensureMailbox()
        try? data.write(to: mailbox.appendingPathComponent(name), options: .atomic)
    }

    private func onScreen(_ element: XCUIElement) -> Bool {
        element.exists && element.frame.width > 0 && element.frame.height > 0
    }

    private func rect(_ frame: CGRect) -> String {
        String(format: "%.0f,%.0f %.0fx%.0f", frame.origin.x, frame.origin.y, frame.size.width, frame.size.height)
    }

    /// Taps the allow button of a system TCC permission alert (Bluetooth, local network, paste).
    /// SpringBoard names these buttons by identifier (`kTCCServiceBluetoothAlways-allow-button`) and
    /// the plain `buttons["Allow"]` lookup misses them — the Round-6 onb-a5 Bluetooth alert stayed
    /// up through every dismissal and blocked the rest of the round.
    private func tapSystemPermissionAllowButton() -> Bool {
        let sb = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let predicate = NSPredicate(format: "identifier ENDSWITH %@", "-allow-button")
        for candidate in sb.buttons.matching(predicate).allElementsBoundByIndex {
            if candidate.exists && candidate.isHittable {
                NSLog("POPREG[live] tap system permission button id=%@", candidate.identifier)
                candidate.tap()
                usleep(500_000)
                return true
            }
        }
        return false
    }

    private func dismissSpringboardAlerts() {
        let sb = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        // The wireless-data consent prompt a fresh install shows before any network use offers
        // "WLAN & Cellular" / "WLAN Only" / "Don't Allow" — grant the first option.
        let labels = ["Allow", "允许", "OK", "好", "Continue", "继续", "Allow Paste", "允许粘贴",
                      "WLAN & Cellular", "无线局域网与蜂窝网络", "WLAN Only", "仅限无线局域网"]
        for _ in 0..<3 {
            var tapped = tapSystemPermissionAllowButton()
            for label in labels {
                let b = sb.buttons[label]
                if b.exists {
                    b.firstMatch.tap()
                    tapped = true
                    usleep(300_000)
                    continue
                }
                let a = sb.alerts.buttons[label]
                if a.exists {
                    a.firstMatch.tap()
                    tapped = true
                    usleep(300_000)
                }
            }
            if !tapped { break }
        }
    }

    /// Dismiss the allow-type alerts either process can put on screen: the system paste prompt
    /// ("Allow Paste") belongs to SpringBoard, while a SwiftUI alert belongs to the app itself.
    private func dismissAnyAlerts() {
        let allow = ["WLAN & Cellular", "无线局域网与蜂窝网络", "WLAN Only", "仅限无线局域网",
                     "Allow Paste", "允许粘贴", "Allow", "允许", "OK", "好", "Continue", "继续"]
        let sb = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        for _ in 0..<3 {
            var tapped = false
            if tapSystemPermissionAllowButton() { continue }
            for label in allow {
                let b = sb.buttons[label]
                if b.exists && b.isHittable {
                    b.tap()
                    tapped = true
                    usleep(500_000)
                    break
                }
            }
            if tapped { continue }
            for label in allow {
                let b = app.alerts.buttons[label]
                if b.exists && b.isHittable {
                    b.tap()
                    tapped = true
                    usleep(500_000)
                    break
                }
            }
            if !tapped { break }
        }
    }

    private func any(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// Group / channel chats still mount the legacy composer: `SendMessageView` → `NativeTextEditor`
    /// is a plain `UITextView` (`CustomUITextField`) with no accessibility id. The identified
    /// `popopx.inputBar.textField` (now also a `UITextView`) belongs to `PopopxInputBar`, which mounts
    /// only for active 1:1 chats (`popopxBarEligible`).
    private func legacyComposerTextView() -> XCUIElement? {
        let h = app.windows.firstMatch.frame.height
        return app.textViews.allElementsBoundByIndex.first { el in
            el.identifier != "popopx.inputBar.textField"
                && onScreen(el) && el.frame.width > 60 && el.frame.height >= 16 && el.frame.midY > h * 0.55
        }
    }

    /// `SendMessageView.sendMessageButton` is an unlabelled icon button (`arrow.up.circle.fill`)
    /// overlaid at the trailing edge of the legacy composer; the voice / flash keys sit in the same
    /// slot only while the message is empty, so after typing the right-hand button on the composer
    /// row is the send key. Located by geometry, not by label.
    private func legacySendButton(near field: XCUIElement) -> XCUIElement? {
        let w = app.windows.firstMatch.frame
        let y = field.frame.midY
        let candidates = app.buttons.allElementsBoundByIndex.filter { b in
            b.exists && b.isEnabled && b.isHittable
                && b.frame.midX > w.width * 0.55
                && abs(b.frame.midY - y) < 70
                && b.frame.midX < w.width && b.frame.minY > 0
                && b.frame.width >= 16 && b.frame.width <= 64
        }
        guard !candidates.isEmpty else { return nil }
        let right = candidates.filter { $0.frame.midX > w.width * 0.7 }
        let pick = right.first ?? candidates.first
        NSLog("POPREG[live] legacy send candidates: %@ picked=%@|%@",
              candidates.map { "\($0.label)|\(rect($0.frame))" }.joined(separator: " ; "),
              pick?.label ?? "", pick.map { rect($0.frame) } ?? "")
        return pick
    }

    /// One read of the accessibility tree, flattened, as plain snapshot values. A live XCUIElement
    /// re-resolves its snapshot on every property access, so walking `allElementsBoundByIndex` raises
    /// "Failed to get matching snapshot: No matches found for Element at index N" when the app
    /// re-renders between the query and the read — Round-7 t1-b-poll's second dump died there (the
    /// 5 s mesh-freshness tick rebuilt the bridge's chat list mid-dump). `snapshot()` reads the tree
    /// once and the walk never re-queries.
    private func snapshotNodes(_ target: XCUIApplication) -> [XCUIElementSnapshot] {
        func flatten(_ node: XCUIElementSnapshot, _ out: inout [XCUIElementSnapshot]) {
            out.append(node)
            for child in node.children { flatten(child, &out) }
        }
        for _ in 0..<3 {
            if let root = try? target.snapshot() {
                var out: [XCUIElementSnapshot] = []
                flatten(root, &out)
                return out
            }
            usleep(300_000)
        }
        return []
    }

    private func visible(_ node: XCUIElementSnapshot) -> Bool {
        node.frame.width > 0 && node.frame.height > 0
    }

    private func dumpState(_ name: String, target: XCUIApplication? = nil) {
        let target = target ?? app
        let nodes = snapshotNodes(target)
        let screenWidth = nodes.first(where: { $0.elementType == .window })?.frame.width ?? nodes.first?.frame.width ?? 0
        let buttons = nodes.filter { $0.elementType == .button && visible($0) }.map {
            ["label": $0.label, "id": $0.identifier, "enabled": $0.isEnabled, "frame": rect($0.frame)]
        }
        let fields = nodes.filter { $0.elementType == .textField && visible($0) }.map {
            ["label": $0.label, "id": $0.identifier, "value": ($0.value as? String) ?? "", "placeholder": $0.placeholderValue ?? "", "enabled": $0.isEnabled, "frame": rect($0.frame)]
        }
        let views = nodes.filter { $0.elementType == .textView && visible($0) }.map {
            ["label": $0.label, "id": $0.identifier, "value": ($0.value as? String) ?? "", "placeholder": $0.placeholderValue ?? "", "enabled": $0.isEnabled, "frame": rect($0.frame)]
        }
        let texts = nodes.filter { $0.elementType == .staticText && visible($0) }.prefix(120).map {
            ["label": $0.label, "id": $0.identifier, "frame": rect($0.frame)]
        }
        let switches = nodes.filter { $0.elementType == .switch && visible($0) }.map {
            ["label": $0.label, "id": $0.identifier, "value": ($0.value as? String) ?? "", "frame": rect($0.frame)]
        }
        let alerts = nodes.filter { $0.elementType == .alert }
        let summary: [String: Any] = [
            "name": name,
            "iso": ISO8601DateFormatter().string(from: Date()),
            "appState": target.state.rawValue,
            "buttons": buttons,
            "textFields": fields,
            "textViews": views,
            "staticTexts": Array(texts),
            "switches": switches,
            "alerts": alerts.count,
            "alertLabels": alerts.prefix(4).map { $0.label },
            "sheets": nodes.filter { $0.elementType == .sheet }.count,
            "keyboards": nodes.filter { $0.elementType == .keyboard }.count
        ]
        if let data = try? JSONSerialization.data(withJSONObject: summary, options: [.prettyPrinted, .sortedKeys]) {
            writeData("\(name).json", data)
        }
        // The text dump re-walks the whole hierarchy and is the slowest part of a state dump on device.
        // The JSON summary and the screenshot are what a verdict is read from, so it is opt-in.
        if textDump {
            writeText("\(name)_ui.txt", String(target.debugDescription.prefix(250_000)))
        }
        writeData("\(name).png", target.screenshot().pngRepresentation)
        NSLog("POPREG[live] dump %@ state=%ld buttons=%d fields=%d", name, target.state.rawValue, buttons.count, fields.count)
        let rows = nodes.filter { $0.elementType == .button && visible($0) && $0.frame.width >= screenWidth * 0.5 }
            .prefix(10).map { $0.label.isEmpty ? $0.identifier : $0.label }
        print("POPROWS[\(name)] \(Array(rows))", terminator: "\n")
        print("POPSTEP[\(name)] state=\(target.state.rawValue) buttons=\(buttons.count) fields=\(fields.count)", terminator: "\n")
    }

    private func waitUntil(_ seconds: TimeInterval, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            if condition() { return true }
            usleep(300_000)
        }
        return condition()
    }

    /// Scroll the list back to its start, which is where a row a previous step just confirmed exists
    /// went when the list re-sorted under it.
    private func swipeToStart() {
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.30))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.68))
        start.press(forDuration: 0.05, thenDragTo: end)
        usleep(600_000)
    }

    /// Tap the row a prefix names. A miss used to be silent and the round then walked the remaining
    /// steps — a composer that never opened, a send that never happened — until the shell's deadline:
    /// the send is the premise of everything after it, so a `require`d miss ends the test here.
    private func tapRow(prefix: String, require: Bool = false) {
        let w = app.windows.firstMatch.frame
        let began = Date()
        while Date() < began.addingTimeInterval(12) {
            let candidates = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", prefix))
                .allElementsBoundByIndex.filter { onScreen($0) && $0.frame.width >= w.width * 0.5 }
            // A row the list kept in the accessibility tree but scrolled up under the pinned header
            // is not hittable: tapping its frame centre lands on the chips (R5 IS: row at y=145,
            // the tap was a no-op and the composer never opened). Only a hittable row counts;
            // otherwise scroll the list back to its start and look again.
            if let row = candidates.first(where: { $0.isHittable }) {
                NSLog("POPREG[live] tap row prefix=%@ label=%@ frame=%@ after=%ds",
                      prefix, row.label, rect(row.frame), Int(Date().timeIntervalSince(began)))
                row.tap()
                print("POPASSERT[tapRow:\(prefix)] ok=1", terminator: "\n")
                return
            }
            let texts = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", prefix))
                .allElementsBoundByIndex.filter { onScreen($0) }
            if let text = texts.first(where: { $0.isHittable }) {
                NSLog("POPREG[live] tap text prefix=%@ label=%@ frame=%@ after=%ds",
                      prefix, text.label, rect(text.frame), Int(Date().timeIntervalSince(began)))
                text.tap()
                print("POPASSERT[tapRow:\(prefix)] ok=1", terminator: "\n")
                return
            }
            swipeToStart()
        }
        NSLog("POPREG[live] no row matching %@ after 12s", prefix)
        print("POPASSERT[tapRow:\(prefix)] ok=0", terminator: "\n")
        guard require else { return }
        dumpState("tap_row_failed_\(prefix)")
        XCTFail("POPASSERT FAIL: no row matching \(prefix) after retrying")
    }

    /// The needles a step names, either one `text` or a `texts` list. Shipped copy is locale-dependent,
    /// so a gate that only knows English would fail a Chinese phone that is behaving perfectly.
    private func needles(from step: [String: Any]) -> [String] {
        if let list = step["texts"] as? [String], !list.isEmpty { return list }
        return [(step["text"] as? String) ?? ""].filter { !$0.isEmpty }
    }

    /// Labels whose text carries `needle` (and `also`, when given): plain `staticTexts` plus the
    /// merged bubble accessibility elements (`Other`) whose single spoken sentence carries the
    /// receipt words ("…, 5:53, Delivered, SMP online encryption") that never appear in
    /// `staticTexts` (Round-6 §10 measured `POPCOUNT[Delivered]=0` on a bubble showing the tick).
    /// One snapshot read per call, for the same re-render reason as `snapshotNodes`.
    private func labelHits(_ needle: String, in target: XCUIApplication, also: String = "") -> [CGRect] {
        snapshotNodes(target).filter { node in
            (node.elementType == .staticText || node.elementType == .other) && visible(node)
                && node.label.contains(needle)
                && (also.isEmpty || node.label.contains(also))
        }.map { $0.frame }
    }

    private func presentNeedle(in target: XCUIApplication, _ needles: [String]) -> String? {
        let labels = snapshotNodes(target)
            .filter { ($0.elementType == .staticText || $0.elementType == .other) && visible($0) }
            .map { $0.label }
        for needle in needles {
            if labels.contains(where: { $0.contains(needle) }) { return needle }
        }
        return nil
    }

    /// A row is a wide button (a contact cell) or, when the list renders it as plain text, that text.
    private func rowPresent(prefix: String) -> Bool {
        let nodes = snapshotNodes(app)
        let screenWidth = nodes.first(where: { $0.elementType == .window })?.frame.width ?? nodes.first?.frame.width ?? 0
        if nodes.contains(where: { $0.elementType == .button && visible($0) && $0.frame.width >= screenWidth * 0.5 && $0.label.contains(prefix) }) {
            return true
        }
        return nodes.contains { $0.elementType == .staticText && visible($0) && $0.label.contains(prefix) }
    }

    /// Tap the first on-screen control whose label is one of `labels`. Exact matches win over substring
    /// matches, buttons win over static texts, and a miss is retried until `timeout` because a sheet
    /// that is still animating in has not yet made its controls hittable.
    private func tapLabel(_ labels: [String], timeout: TimeInterval) -> String? {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            for label in labels {
                let b = app.buttons.matching(NSPredicate(format: "label == %@", label))
                    .allElementsBoundByIndex.first { onScreen($0) && $0.isHittable }
                if let b {
                    let hit = b.label
                    NSLog("POPREG[live] tap exact button label=%@ frame=%@", hit, rect(b.frame))
                    b.tap()
                    return hit
                }
                let t = app.staticTexts.matching(NSPredicate(format: "label == %@", label))
                    .allElementsBoundByIndex.first { onScreen($0) && $0.isHittable }
                if let t {
                    let hit = t.label
                    NSLog("POPREG[live] tap exact text label=%@ frame=%@", hit, rect(t.frame))
                    t.tap()
                    return hit
                }
            }
            for label in labels {
                let b = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", label))
                    .allElementsBoundByIndex.first { onScreen($0) && $0.isHittable }
                if let b {
                    let hit = b.label
                    NSLog("POPREG[live] tap button label=%@ frame=%@", hit, rect(b.frame))
                    b.tap()
                    return hit
                }
                let t = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", label))
                    .allElementsBoundByIndex.first { onScreen($0) && $0.isHittable }
                if let t {
                    let hit = t.label
                    NSLog("POPREG[live] tap text label=%@ frame=%@", hit, rect(t.frame))
                    t.tap()
                    return hit
                }
            }
            usleep(400_000)
        } while Date() < deadline
        return nil
    }

    private func goBack() {
        for label in ["Back", "返回", "消息", "Messages"] {
            let matches = app.buttons.matching(NSPredicate(format: "label == %@", label))
                .allElementsBoundByIndex.filter { onScreen($0) && $0.isHittable && $0.frame.minX < 120 }
            if let button = matches.first {
                NSLog("POPREG[live] back via button %@ frame=%@", label, rect(button.frame))
                button.tap()
                usleep(1_500_000)
                return
            }
        }
        let w = app.windows.firstMatch.frame
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 8 / w.width, dy: 0.45))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.8, dy: 0.45))
        start.press(forDuration: 0.2, thenDragTo: end)
        usleep(1_500_000)
    }

    func testLiveSpec() throws {
        ensureMailbox()
        // A gate that has contradicted itself has already cost the round its premise: the island is
        // offline, the neighbour is not in range, or the radio never came back. Continuing would spend
        // the remaining steps, and the shell's timeout, proving nothing.
        continueAfterFailure = false
        let env = ProcessInfo.processInfo.environment
        let specText = env["POPOPX_LIVE_SPEC"] ?? "{\"steps\":[{\"action\":\"launch\"},{\"action\":\"dump\",\"name\":\"shell\"}]}"
        writeText("spec_used.json", specText)
        guard let data = specText.data(using: .utf8),
              let spec = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            XCTFail("bad POPOPX_LIVE_SPEC")
            return
        }
        let launchArgs = (spec["launchArgs"] as? [String]) ?? []
        let launchEnv = (spec["launchEnv"] as? [String: String]) ?? [:]
        let steps = (spec["steps"] as? [[String: Any]]) ?? []
        textDump = spec["textDump"] as? Bool ?? false
        app.launchArguments = launchArgs
        app.launchEnvironment = launchEnv

        var log: [[String: Any]] = []
        for (index, step) in steps.enumerated() {
            let action = (step["action"] as? String) ?? ""
            var entry: [String: Any] = ["index": index, "action": action]
            switch action {
            case "launch":
                app.launch()
                usleep(4_000_000)
                dismissSpringboardAlerts()
                usleep(1_000_000)
                entry["launched"] = true
            case "activate":
                app.activate()
                usleep(2_500_000)
                entry["activated"] = true
            case "tapRow":
                tapRow(prefix: (step["prefix"] as? String) ?? "", require: step["require"] as? Bool ?? false)
                usleep(2_500_000)
            case "waitForField":
                let timeout = (step["timeout"] as? Double) ?? 40
                let field = any("popopx.inputBar.textField")
                var ok = field.waitForExistence(timeout: min(timeout, 12))
                var legacy = false
                if ok {
                    let deadline = Date().addingTimeInterval(min(timeout, 30))
                    while Date() < deadline {
                        if field.isHittable && field.isEnabled { break }
                        usleep(500_000)
                    }
                    entry["hittable"] = field.isHittable
                    entry["enabled"] = field.isEnabled
                    entry["frame"] = rect(field.frame)
                } else {
                    let deadline = Date().addingTimeInterval(max(timeout - 12, 5))
                    while Date() < deadline {
                        if let tv = legacyComposerTextView(), tv.isHittable && tv.isEnabled { break }
                        usleep(500_000)
                    }
                    if let tv = legacyComposerTextView() {
                        ok = true
                        legacy = true
                        entry["hittable"] = tv.isHittable
                        entry["enabled"] = tv.isEnabled
                        entry["frame"] = rect(tv.frame)
                    }
                }
                entry["exists"] = ok
                entry["legacy"] = legacy
            case "typeAndSend":
                let text = (step["text"] as? String) ?? "LIVE-EMPTY"
                let mustSend = step["require"] as? Bool ?? false
                var legacy = false
                var field = any("popopx.inputBar.textField")
                let barReady = field.waitForExistence(timeout: legacyComposerTextView() != nil ? 0.5 : 15)
                    && field.isHittable && field.isEnabled
                if barReady {
                    // reskinned 1:1 bar (`popopx.inputBar.*`)
                } else if let tv = legacyComposerTextView(), tv.isHittable, tv.isEnabled {
                    legacy = true
                    field = tv
                } else {
                    entry["error"] = "field unavailable"
                    dumpState("type_failed_\(index)")
                    // The send is what every later step measures, so a composer that will not take it
                    // is a contradicted premise, not a step to skip.
                    print("POPASSERT[send:\(text)] ok=0", terminator: "\n")
                    log.append(entry)
                    if mustSend {
                        XCTFail("POPASSERT FAIL step=\(index): composer unavailable for \(text)")
                    }
                    break
                }
                entry["legacyComposer"] = legacy
                if !legacy {
                    let clear = any("popopx.inputBar.clearButton")
                    if clear.exists && clear.isHittable {
                        clear.tap()
                        usleep(400_000)
                    }
                }
                field.tap()
                usleep(400_000)
                var typedValue = ""
                if legacy {
                    // Bulk XCUI typeText outruns the legacy composer's deferred caret write-back
                    // (SwiftUI re-renders on every change while the selection binding lags a
                    // main-loop turn), so characters land at a stale caret and the text scrambles.
                    // Type one character per settled turn and check what the field really holds.
                    let charDelay = useconds_t((step["charDelayMs"] as? Int) ?? 120)
                    func slowType() {
                        for ch in text {
                            field.typeText(String(ch))
                            usleep(charDelay)
                        }
                        usleep(1_000_000)
                    }
                    slowType()
                    typedValue = (field.value as? String) ?? ""
                    if typedValue != text {
                        let dels = String(repeating: XCUIKeyboardKey.delete.rawValue, count: typedValue.count + 2)
                        field.typeText(dels)
                        usleep(800_000)
                        slowType()
                        typedValue = (field.value as? String) ?? ""
                    }
                    entry["typedValue"] = typedValue
                } else {
                    field.typeText(text)
                    usleep(1_500_000)
                    typedValue = (field.value as? String) ?? ""
                }
                let keyboard = app.keyboards.firstMatch
                let screenH = app.windows.firstMatch.frame.height
                var send: XCUIElement?
                var sendReady = false
                if legacy {
                    sendReady = waitUntil(10) {
                        if let b = legacySendButton(near: field) { send = b; return true }
                        return false
                    }
                } else {
                    let outlined = any("popopx.inputBar.sendButton")
                    sendReady = waitUntil(10) {
                        outlined.exists && outlined.isEnabled && outlined.isHittable && outlined.frame.minY < screenH * 0.68
                    }
                    if sendReady { send = outlined }
                }
                entry["sendReady"] = sendReady
                entry["fieldValue"] = (field.value as? String) ?? ""
                if sendReady, let send {
                    entry["sendFrame"] = rect(send.frame)
                    entry["keyboardTop"] = keyboard.exists ? rect(keyboard.frame) : "none"
                    send.tap()
                    entry["sent"] = true
                    print("POPSTEP[sent] text=\(text) step=\(index)", terminator: "\n")
                    usleep(1_500_000)
                } else {
                    dumpState("send_not_ready_\(index)")
                    print("POPASSERT[send:\(text)] ok=0", terminator: "\n")
                    if mustSend {
                        XCTFail("POPASSERT FAIL step=\(index): send control not ready for \(text)")
                    }
                }
            case "sleep":
                let seconds = (step["seconds"] as? Double) ?? 1
                usleep(useconds_t(seconds * 1_000_000))
            case "dump":
                let name = (step["name"] as? String) ?? "dump_\(index)"
                dumpState(name)
            case "back":
                goBack()
            case "tapText":
                let texts: [String]
                if let list = step["texts"] as? [String], !list.isEmpty { texts = list }
                else { texts = [(step["text"] as? String) ?? ""].filter { !$0.isEmpty } }
                let timeout = (step["timeout"] as? Double) ?? 6
                if let hit = tapLabel(texts, timeout: timeout) {
                    entry["tapped"] = hit
                    usleep(1_200_000)
                } else {
                    entry["error"] = "text not found"
                    if step["require"] as? Bool == true {
                        dumpState("tap_text_failed_\(index)")
                        XCTFail("POPASSERT FAIL step=\(index): no control labelled \(texts)")
                    }
                }
            case "tapSwitch":
                var labels: [String] = []
                if let list = step["labels"] as? [String], !list.isEmpty { labels = list }
                if let one = step["label"] as? String, !one.isEmpty { labels.append(one) }
                let label = labels.first ?? ""
                let want = step["value"] as? String
                // A SwiftUI Toggle exposes the labelled row as a switch whose text area can answer
                // a tap without flipping the control, and the real toggle as an unlabelled switch
                // at the row's right edge; a tap during the list's settle animation is also lost.
                // So: tap, re-read, and retry through both handles until the value actually moves.
                func rowEl() -> XCUIElement {
                    for l in labels {
                        let sw = app.switches.matching(NSPredicate(format: "label CONTAINS %@", l)).firstMatch
                        if sw.exists { return sw }
                    }
                    return app.switches.matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
                }
                func switchNearRow() -> XCUIElement? {
                    let row = rowEl()
                    guard row.exists else { return nil }
                    let midY = row.frame.midY
                    return app.switches.allElementsBoundByIndex.first {
                        $0.label.isEmpty && abs($0.frame.midY - midY) < 20 && onScreen($0)
                    }
                }
                let appearDeadline = Date().addingTimeInterval((step["timeout"] as? Double) ?? 10)
                while Date() < appearDeadline && !(rowEl().exists && rowEl().isHittable) { usleep(400_000) }
                let initialRow = rowEl()
                entry["before"] = initialRow.exists ? (initialRow.value as? String) ?? "" : "missing"
                var attempts: [String] = []
                var current = entry["before"] as? String ?? ""
                for attempt in 0..<4 {
                    if let want, current == want { break }
                    if want == nil && attempt > 0 { break }
                    let handle: XCUIElement
                    if attempt % 2 == 0, let near = switchNearRow() { handle = near } else { handle = rowEl() }
                    let hittable = handle.waitForExistence(timeout: 4) && handle.isHittable
                    if hittable { handle.tap() }
                    usleep(1_400_000)
                    let reReadRow = rowEl()
                    let reRead = (reReadRow.exists ? (reReadRow.value as? String) ?? "" : "missing")
                    attempts.append("\(attempt):\(hittable ? "tap" : "miss")>\(reRead)")
                    current = reRead
                }
                entry["after"] = current
                entry["attempts"] = attempts
                entry["reached"] = (want == nil) || (want == current)
                print("POPSW[\(label)] \(entry["before"] ?? "?") -> \(current) \(attempts)", terminator: "\n")
                if entry["reached"] as? Bool == false {
                    dumpState("switch_stuck_\(index)")
                    if step["require"] as? Bool == true {
                        XCTFail("POPASSERT FAIL step=\(index): \(label) stuck at \(current), wanted \(want ?? "?")")
                    }
                }
            case "tapID":
                let identifier = (step["id"] as? String) ?? ""
                let el = any(identifier)
                let timeout = (step["timeout"] as? Double) ?? 8
                let deadline = Date().addingTimeInterval(timeout)
                var tapped = false
                repeat {
                    if el.exists && el.isHittable {
                        entry["frame"] = rect(el.frame)
                        el.tap()
                        entry["tapped"] = true
                        tapped = true
                        usleep(1_200_000)
                        break
                    }
                    // A chat list left scrolled (a re-tap of the Messages tab jumps to the unread)
                    // reports the pinned header's "+" as not hittable until the list is back at
                    // its start (R5 IS: list scrolled two rows, plus existed but the tap was a
                    // no-op and the menu never opened).
                    if identifier == "popopx.header.plus" { swipeToStart() }
                    usleep(300_000)
                } while Date() < deadline
                if !tapped { entry["error"] = "id not hittable" }
            case "tapButton":
                var labels: [String] = []
                if let list = step["labels"] as? [String], !list.isEmpty { labels = list }
                if let one = step["label"] as? String, !one.isEmpty { labels.append(one) }
                let timeout = (step["timeout"] as? Double) ?? 6
                if let hit = tapLabel(labels, timeout: timeout) {
                    entry["tapped"] = hit
                    usleep(1_200_000)
                } else {
                    entry["error"] = "button not found"
                    if step["require"] as? Bool == true {
                        dumpState("tap_button_failed_\(index)")
                        XCTFail("POPASSERT FAIL step=\(index): no button labelled \(labels)")
                    }
                }
            case "dismissAlerts":
                dismissAnyAlerts()
                entry["dismissed"] = true
            case "typeIntoField":
                // The xctestrun env transport collapses a literal "//" (https:// arrived as https:/),
                // so a link is carried base64url-encoded: urlsafe alphabet has no '/'.
                let text: String
                if let b64 = step["textB64"] as? String, !b64.isEmpty {
                    var s = b64.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
                    while s.count % 4 != 0 { s.append("=") }
                    text = String(data: Data(base64Encoded: s) ?? Data(), encoding: .utf8) ?? ""
                } else {
                    text = (step["text"] as? String) ?? ""
                }
                let timeout = (step["timeout"] as? Double) ?? 8
                let field: XCUIElement
                if let identifier = step["id"] as? String, !identifier.isEmpty {
                    field = any(identifier)
                } else {
                    let hint = (step["hint"] as? String) ?? ""
                    let predicate = NSPredicate(
                        format: "placeholderValue CONTAINS %@ OR label CONTAINS %@ OR value CONTAINS %@",
                        hint, hint, hint
                    )
                    field = app.textFields.matching(predicate).firstMatch
                }
                let exists = field.waitForExistence(timeout: timeout)
                let ready = exists && waitUntil(timeout) { field.isHittable && field.isEnabled }
                entry["exists"] = exists
                entry["hittable"] = ready
                if ready {
                    field.tap()
                    usleep(500_000)
                    let current = (field.value as? String) ?? ""
                    if step["clear"] as? Bool == true && !current.isEmpty {
                        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: current.count))
                        usleep(300_000)
                    }
                    field.typeText(text)
                    usleep(700_000)
                    var value = (field.value as? String) ?? ""
                    var retried = false
                    // Consecutive identical keystrokes can drop one (the `//` in a URL came back as `/`).
                    // On a read-back mismatch, retype once with the string split at every repeated-character
                    // boundary so no two identical keystrokes are adjacent.
                    if value != text {
                        retried = true
                        if !value.isEmpty {
                            field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: value.count))
                            usleep(400_000)
                        }
                        var pieces: [String] = []
                        var cur = ""
                        var prev: Character? = nil
                        for ch in text {
                            if let p = prev, p == ch, !cur.isEmpty {
                                pieces.append(cur)
                                cur = String(ch)
                            } else {
                                cur.append(ch)
                            }
                            prev = ch
                        }
                        if !cur.isEmpty { pieces.append(cur) }
                        for (i, piece) in pieces.enumerated() {
                            field.typeText(piece)
                            usleep(i == pieces.count - 1 ? 500_000 : 200_000)
                        }
                        value = (field.value as? String) ?? ""
                    }
                    if step["submit"] as? Bool == true {
                        field.typeText("\n")
                        usleep(700_000)
                        value = (field.value as? String) ?? ""
                    }
                    entry["retried"] = retried
                    entry["exact"] = value == text
                    entry["valueChars"] = value.count
                    entry["typed"] = true
                    // The typed text can be an invite link: report its length, never the value.
                    print("POPSTEP[typed] step=\(index) chars=\(text.count) value_chars=\(value.count) exact=\(value == text ? 1 : 0) retried=\(retried ? 1 : 0)", terminator: "\n")
                } else {
                    entry["error"] = "field not found"
                    dumpState("type_into_failed_\(index)")
                    if step["require"] as? Bool == true {
                        XCTFail("POPASSERT FAIL step=\(index): text field unavailable")
                    }
                }
            case "swipeLeft":
                let w = app.windows.firstMatch.frame
                let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.85, dy: 0.45))
                let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.45))
                start.press(forDuration: 0.05, thenDragTo: end)
                usleep(1_000_000)
            case "swipeUp", "swipeDown":
                let x = (step["x"] as? Double) ?? 0.5
                let fromY = (step["fromY"] as? Double) ?? (action == "swipeUp" ? 0.72 : 0.35)
                let toY = (step["toY"] as? Double) ?? (action == "swipeUp" ? 0.35 : 0.72)
                let start = app.coordinate(withNormalizedOffset: CGVector(dx: x, dy: fromY))
                let end = app.coordinate(withNormalizedOffset: CGVector(dx: x, dy: toY))
                start.press(forDuration: 0.05, thenDragTo: end)
                usleep(1_000_000)
            case "countText":
                // Bubble counts go to stdout so the verdict does not depend on the runner
                // container path (the mailbox lives in the test-runner sandbox, not the app's).
                // `also` narrows a merged bubble label to one message ("Delivered" + its text).
                let needle = (step["text"] as? String) ?? ""
                let also = (step["also"] as? String) ?? ""
                let hits = labelHits(needle, in: app, also: also)
                let ys = hits.map { Int($0.minY) }
                let label = also.isEmpty ? needle : "\(needle)+\(also)"
                entry["count"] = hits.count
                entry["y"] = ys
                print("POPCOUNT[\(label)] count=\(hits.count) y=\(ys)", terminator: "\n")
                NSLog("POPREG[live] count %@=%ld", label, hits.count)
            case "waitText":
                // Dead waits are the difference between a six-minute round and an hour: the step
                // returns the moment the copy is on screen and only sleeps up to the bound.
                let wanted = needles(from: step)
                let timeout = (step["timeout"] as? Double) ?? 30
                let began = Date()
                let hit = waitUntil(timeout) { presentNeedle(in: app, wanted) != nil }
                let waited = Int(Date().timeIntervalSince(began) * 1000)
                entry["waitedMs"] = waited
                if let needle = presentNeedle(in: app, wanted) { entry["needle"] = needle }
                print("POPWAIT[\(wanted.joined(separator: "|"))] found=\(hit ? 1 : 0) waited_ms=\(waited)", terminator: "\n")
            case "assertAbsent":
                // Fail-fast gates: a preflight that is wrong ends the round here — and the outer shell
                // restores the phone's network on the way out — instead of at the deadline.
                let wanted = needles(from: step)
                let timeout = (step["timeout"] as? Double) ?? 12
                let gone = waitUntil(timeout) { presentNeedle(in: app, wanted) == nil }
                entry["gone"] = gone
                print("POPASSERT[absent:\(wanted.joined(separator: "|"))] ok=\(gone ? 1 : 0)", terminator: "\n")
                if !gone {
                    dumpState("assert_absent_failed_\(index)")
                    XCTFail("POPASSERT FAIL step=\(index): 「\(presentNeedle(in: app, wanted) ?? "?")」 still on screen")
                }
            case "requireRow":
                let prefix = (step["prefix"] as? String) ?? ""
                let timeout = (step["timeout"] as? Double) ?? 25
                let hit = waitUntil(timeout) { rowPresent(prefix: prefix) }
                entry["found"] = hit
                print("POPASSERT[row:\(prefix)] found=\(hit ? 1 : 0)", terminator: "\n")
                if !hit {
                    dumpState("require_row_failed_\(index)")
                    XCTFail("POPASSERT FAIL step=\(index): no row matching \(prefix)")
                }
            case "openSettings":
                let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
                settings.launch()
                usleep(3_000_000)
                dismissSpringboardAlerts()
                dumpState((step["name"] as? String) ?? "settings", target: settings)
            case "settingsTapSwitch":
                let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
                settings.activate()
                usleep(800_000)
                var labels: [String] = []
                if let list = step["labels"] as? [String], !list.isEmpty { labels = list }
                if let one = step["label"] as? String, !one.isEmpty { labels.append(one) }
                let label = labels.first ?? ""
                let want = step["value"] as? String
                // iOS Settings exposes the *row* under the label and the real toggle as an
                // unlabelled switch at the row's right edge, and a tap that lands during the
                // list's settle animation returns success having changed nothing. So: tap,
                // re-read, and retry through the other handles until the value actually moves.
                // The row is localised by the phone's system language, so a step can name both.
                func rowEl() -> XCUIElement {
                    for l in labels {
                        let sw = settings.switches.matching(NSPredicate(format: "label CONTAINS %@", l)).firstMatch
                        if sw.exists { return sw }
                    }
                    return settings.switches.matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
                }
                func textEl() -> XCUIElement {
                    for l in labels {
                        let t = settings.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", l)).firstMatch
                        if t.exists { return t }
                    }
                    return settings.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", label)).firstMatch
                }
                func switchNearRow() -> XCUIElement? {
                    let row = rowEl()
                    guard row.exists else { return nil }
                    let midY = row.frame.midY
                    return settings.switches.allElementsBoundByIndex.first {
                        $0.label.isEmpty && abs($0.frame.midY - midY) < 20 && onScreen($0)
                    }
                }
                let initialRow = rowEl()
                entry["before"] = initialRow.exists ? (initialRow.value as? String) ?? "" : "missing"
                var attempts: [String] = []
                var current = entry["before"] as? String ?? ""
                for attempt in 0..<4 {
                    if let want, current == want { break }
                    let handle: XCUIElement
                    switch attempt % 3 {
                    case 0: handle = rowEl()
                    case 1: handle = textEl()
                    default:
                        if let near = switchNearRow() { handle = near } else { handle = rowEl() }
                    }
                    let hittable = handle.waitForExistence(timeout: 4) && handle.isHittable
                    if hittable { handle.tap() }
                    usleep(1_400_000)
                    let reReadRow = rowEl()
                    let reRead = (reReadRow.exists ? (reReadRow.value as? String) ?? "" : "missing")
                    attempts.append("\(attempt):\(hittable ? "tap" : "miss")>\(reRead)")
                    current = reRead
                    settings.activate()
                    usleep(400_000)
                }
                entry["after"] = current
                entry["attempts"] = attempts
                entry["reached"] = (want == nil) || (want == current)
                print("POPSW[\(label)] \(entry["before"] ?? "?") -> \(current) \(attempts)", terminator: "\n")
                if entry["reached"] as? Bool == false {
                    dumpState("settings_stuck_\(label.replacingOccurrences(of: " ", with: "_"))_\(index)", target: settings)
                    // A preflight switch the phone will not set has already voided the round's premise
                    // (island offline, or Bluetooth back on), so say so at the step instead of letting
                    // the scenario run its remaining minutes against the wrong radio state.
                    if step["require"] as? Bool == true {
                        XCTFail("POPASSERT FAIL step=\(index): \(label) stuck at \(current), wanted \(want ?? "?")")
                    }
                }
            case "settingsTapButton":
                let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
                settings.activate()
                usleep(800_000)
                let label = (step["label"] as? String) ?? ""
                let buttons = settings.buttons.matching(NSPredicate(format: "label CONTAINS %@", label))
                    .allElementsBoundByIndex.filter { onScreen($0) && $0.isHittable }
                if let b = buttons.first {
                    let hit = b.label
                    b.tap()
                    entry["tapped"] = hit
                    usleep(1_200_000)
                } else {
                    entry["error"] = "settings button not found"
                }
            default:
                entry["error"] = "unknown action"
            }
            log.append(entry)
        }
        if let data = try? JSONSerialization.data(withJSONObject: log, options: [.prettyPrinted, .sortedKeys]) {
            writeData("live_result.json", data)
        }
    }
}
