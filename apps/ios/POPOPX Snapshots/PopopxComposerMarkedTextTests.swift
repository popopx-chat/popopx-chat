import UIKit
import XCTest
@testable import POPOPX

final class PopopxComposerMarkedTextTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()

    /// A physical device cannot read the Mac checkout behind `#filePath`; on-device runs may
    /// stage the same files under the host app's Documents directory instead.
    private static let deviceSnapshotRoot = FileManager.default
        .urls(for: .documentDirectory, in: .userDomainMask)
        .first?
        .appendingPathComponent("PopopxSourceSnapshot", isDirectory: true)

    private func source(_ relativePath: String) throws -> String {
        let hostURL = Self.repoRoot.appendingPathComponent(relativePath)
        let snapshotURL = Self.deviceSnapshotRoot?.appendingPathComponent(relativePath)
        let url: URL
        if FileManager.default.fileExists(atPath: hostURL.path) {
            url = hostURL
        } else if let snapshotURL, FileManager.default.fileExists(atPath: snapshotURL.path) {
            url = snapshotURL
        } else {
            throw XCTSkip("No source checkout or device source snapshot for \(relativePath).")
        }
        return PopopxHealthPrivacyTests.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    // MARK: - Committed-text extraction

    func testCommittedTextStripsOnlyTheMarkedRange() {
        XCTAssertEqual(PopopxComposerMarkedText.committedText("hello", markedRange: nil), "hello")
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("hello", markedRange: NSRange(location: NSNotFound, length: 0)),
            "hello"
        )
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("hello", markedRange: NSRange(location: 5, length: 0)),
            "hello"
        )
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("hello ni", markedRange: NSRange(location: 6, length: 2)),
            "hello "
        )
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("nihello", markedRange: NSRange(location: 0, length: 2)),
            "hello"
        )
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("hi 你好", markedRange: NSRange(location: 3, length: 2)),
            "hi "
        )
        // "😀" occupies two UTF-16 units; the marked pinyin starts after it.
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("😀ni", markedRange: NSRange(location: 2, length: 2)),
            "😀"
        )
        // Out-of-bounds ranges clamp instead of trapping.
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("abc", markedRange: NSRange(location: 2, length: 10)),
            "ab"
        )
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText("abc", markedRange: NSRange(location: 99, length: 3)),
            "abc"
        )
    }

    // MARK: - UIKit field marked-composition handling

    @MainActor
    func testComposerFieldExternalClearDropsMarkedPinyin() {
        let field = PopopxComposerUITextView(
            frame: CGRect(x: 0, y: 0, width: 300, height: 44),
            textContainer: nil
        )
        field.setTextFromBinding("hello")
        field.setMarkedText("ni", selectedRange: NSRange(location: 2, length: 0))
        XCTAssertEqual(field.text, "helloni")
        XCTAssertNotNil(field.markedTextRange)
        XCTAssertEqual(
            PopopxComposerMarkedText.committedText(
                field.text ?? "",
                markedRange: PopopxComposerMarkedText.markedRange(in: field)
            ),
            "hello"
        )

        // A successful send clears the binding; the field must drop the uncommitted pinyin with it
        // instead of letting the next focus resignation commit "ni" back into the box.
        field.setTextFromBinding("")
        XCTAssertEqual(field.text, "")
        XCTAssertNil(field.markedTextRange)
    }

    @MainActor
    func testComposerFieldExternalBindingReplacementWinsOverMarkedComposition() {
        let field = PopopxComposerUITextView(
            frame: CGRect(x: 0, y: 0, width: 300, height: 44),
            textContainer: nil
        )
        field.setTextFromBinding("hello")
        field.setMarkedText("ni", selectedRange: NSRange(location: 2, length: 0))
        XCTAssertNotNil(field.markedTextRange)

        // Draft restore / emoji insertion replaces the visible text instead of being swallowed.
        field.setTextFromBinding("draft")
        XCTAssertEqual(field.text, "draft")
        XCTAssertNil(field.markedTextRange)
        XCTAssertEqual(field.selectedRange, NSRange(location: 5, length: 0))
    }

    @MainActor
    func testComposerFieldDiscardMarkedCompositionRestoresCommittedText() {
        let field = PopopxComposerUITextView(
            frame: CGRect(x: 0, y: 0, width: 300, height: 44),
            textContainer: nil
        )
        field.setTextFromBinding("hello")
        field.setMarkedText("ni", selectedRange: NSRange(location: 2, length: 0))
        XCTAssertNotNil(field.markedTextRange)

        field.discardMarkedComposition()
        XCTAssertEqual(field.text, "hello")
        XCTAssertNil(field.markedTextRange)
        XCTAssertEqual(field.selectedRange, NSRange(location: 5, length: 0))
    }

    // MARK: - Draft cache

    @MainActor
    func testDraftCacheSavesRestoresAndClearsOnlyTheMatchingChat() {
        let model = ChatModel.shared
        let previousDraft = model.draft
        let previousKey = model.draftChatId
        defer {
            model.draft = previousDraft
            model.draftChatId = previousKey
        }

        let chatKey = "composer-marked-test-chat"
        let draft = ComposeState(message: "已确认正文")
        PopopxComposerDraftCache.save(draft, chatKey: chatKey, into: model)
        XCTAssertEqual(model.draft?.message, "已确认正文")
        XCTAssertEqual(model.draftChatId, chatKey)
        XCTAssertEqual(
            PopopxComposerDraftCache.restore(chatKey: chatKey, forwarding: false, from: model)?.message,
            "已确认正文"
        )
        XCTAssertNil(PopopxComposerDraftCache.restore(chatKey: chatKey, forwarding: true, from: model))
        XCTAssertNil(PopopxComposerDraftCache.restore(chatKey: "another-chat", forwarding: false, from: model))

        PopopxComposerDraftCache.clear(chatKey: "another-chat", in: model)
        XCTAssertEqual(model.draftChatId, chatKey)
        XCTAssertEqual(model.draft?.message, "已确认正文")

        PopopxComposerDraftCache.clear(chatKey: chatKey, in: model)
        XCTAssertNil(model.draft)
        XCTAssertNil(model.draftChatId)
        XCTAssertNil(PopopxComposerDraftCache.restore(chatKey: chatKey, forwarding: false, from: model))

        PopopxComposerDraftCache.save(ComposeState(message: "no chat key"), chatKey: nil, into: model)
        XCTAssertNil(model.draft)
        XCTAssertNil(model.draftChatId)
    }

    @MainActor
    func testCommittedDraftSurvivesMarkedPinyinAndClearsAtomicallyOnSend() {
        let model = ChatModel.shared
        let previousDraft = model.draft
        let previousKey = model.draftChatId
        defer {
            model.draft = previousDraft
            model.draftChatId = previousKey
        }

        let chatKey = "composer-marked-test-send"
        let field = PopopxComposerUITextView(
            frame: CGRect(x: 0, y: 0, width: 300, height: 44),
            textContainer: nil
        )
        field.setTextFromBinding("已确认")
        field.setMarkedText("ni", selectedRange: NSRange(location: 2, length: 0))
        let committed = PopopxComposerMarkedText.committedText(
            field.text ?? "",
            markedRange: PopopxComposerMarkedText.markedRange(in: field)
        )
        XCTAssertEqual(committed, "已确认")

        PopopxComposerDraftCache.save(ComposeState(message: committed), chatKey: chatKey, into: model)
        XCTAssertEqual(model.draft?.message, "已确认")

        // Successful send: clear the composer surface and the draft cache together.
        field.setTextFromBinding("")
        let clearedState = ComposeState()
        PopopxComposerDraftCache.clear(chatKey: chatKey, in: model)
        XCTAssertEqual(field.text, "")
        XCTAssertNil(field.markedTextRange)
        XCTAssertTrue(clearedState.empty)
        XCTAssertNil(PopopxComposerDraftCache.draft(chatKey: chatKey, in: model))
        XCTAssertNil(model.draftChatId)
    }

    // MARK: - Source wiring

    func testComposerFieldIsCommittedOnlyUIKitEditor() throws {
        let inputBar = try source("apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift")
        XCTAssertTrue(inputBar.contains("PopopxComposerTextEditor("))
        XCTAssertTrue(inputBar.contains("PopopxComposerMarkedText.markedRange(in: field)"))
        XCTAssertTrue(inputBar.contains("PopopxComposerMarkedText.committedText("))
        XCTAssertTrue(inputBar.contains("field.discardMarkedComposition()"))
        XCTAssertTrue(inputBar.contains("override func resignFirstResponder()"))
        XCTAssertFalse(
            inputBar.contains("TextField(LocalizedStringKey(placeholder), text: $text, axis: .vertical)"),
            "the SwiftUI TextField binding carried marked pinyin and swallowed external clears"
        )

        let native = try source("apps/ios/Shared/Views/Chat/ComposeMessage/NativeTextEditor.swift")
        XCTAssertTrue(native.contains("PopopxComposerMarkedText.committedText"))
        XCTAssertTrue(native.contains("override func resignFirstResponder()"))
    }

    func testSuccessfulSendClearsDraftCacheInsideClearState() throws {
        let compose = try source("apps/ios/Shared/Views/Chat/ComposeMessage/ComposeView.swift")

        let clearStart = try XCTUnwrap(compose.range(of: "private func clearState(live: Bool = false)")?.lowerBound)
        let clearEnd = try XCTUnwrap(
            compose.range(of: "private func saveCurrentDraft()", range: clearStart..<compose.endIndex)?.lowerBound
        )
        let clearState = String(compose[clearStart..<clearEnd])
        let draftClearIndex = try XCTUnwrap(clearState.range(of: "clearCurrentDraft()")?.lowerBound)
        let resetIndex = try XCTUnwrap(clearState.range(of: "composeState = ComposeState()")?.lowerBound)
        XCTAssertLessThan(draftClearIndex, resetIndex, "draft cache clears in the same non-live branch as the composer state")
        XCTAssertTrue(clearState.contains("if live {"))

        let sendStart = try XCTUnwrap(compose.range(of: "private func sendMessageAsync(")?.lowerBound)
        let sendEnd = try XCTUnwrap(
            compose.range(of: "func mediaContent(", range: sendStart..<compose.endIndex)?.lowerBound
        )
        let send = String(compose[sendStart..<sendEnd])
        let captureIndex = try XCTUnwrap(send.range(of: "let forwardingDraft: ComposeState? = wasForwarding")?.lowerBound)
        let sendClearIndex = try XCTUnwrap(
            send.range(of: "clearState(live: live)", range: captureIndex..<send.endIndex)?.lowerBound
        )
        XCTAssertLessThan(captureIndex, sendClearIndex)
        XCTAssertTrue(send.contains("if let forwardingDraft"))

        let secureStart = try XCTUnwrap(compose.range(of: "private func popopxAfterSecureSend()")?.lowerBound)
        let secureEnd = try XCTUnwrap(
            compose.range(of: "private func popopxSendSecureImage(", range: secureStart..<compose.endIndex)?.lowerBound
        )
        let secure = String(compose[secureStart..<secureEnd])
        XCTAssertTrue(secure.contains("clearCurrentDraft()"))

        let composerSendStart = try XCTUnwrap(compose.range(of: "private func popopxComposerSend(")?.lowerBound)
        let composerSendEnd = try XCTUnwrap(
            compose.range(of: "private func popopxVoiceHoldStart(", range: composerSendStart..<compose.endIndex)?.lowerBound
        )
        let composerSend = String(compose[composerSendStart..<composerSendEnd])
        XCTAssertTrue(composerSend.contains("await MainActor.run { clearCurrentDraft() }"))
    }
}
