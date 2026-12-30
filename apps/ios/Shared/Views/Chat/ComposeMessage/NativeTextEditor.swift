//
//  NativeTextEditor.swift
//  POPOPX (iOS)
//
//  Created by Avently on 15.12.2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import SwiftyGif
import POPOPXChat
import PhotosUI

struct NativeTextEditor: UIViewRepresentable {
    @Binding var text: String
    @Binding var disableEditing: Bool
    @Binding var height: CGFloat
    @Binding var focused: Bool
    @Binding var lastUnfocusedDate: Date
    @Binding var placeholder: String?
    @Binding var selectedRange: NSRange
    let onImagesAdded: ([UploadContent]) -> Void

    static let minHeight: CGFloat = 39

    func makeUIView(context: Context) -> CustomUITextField {
        let field = CustomUITextField(parent: self, height: _height)
        field.backgroundColor = .clear
        field.text = text
        field.textAlignment = alignment(text)
        field.autocapitalizationType = .sentences
        field.setOnTextChangedListener { newText, images in
            if !disableEditing {
                text = newText
                field.textAlignment = alignment(text)
                field.updateFont()
                // Speed up the process of updating layout, reduce jumping content on screen
                field.updateHeight()
            } else {
                field.text = text
            }
            if !images.isEmpty {
                onImagesAdded(images)
            }
        }
        field.setOnFocusChangedListener {
            focused = $0
            if !focused {
                lastUnfocusedDate = .now
            }
        }
        field.delegate = field
        field.textContainerInset = UIEdgeInsets(top: 8, left: 5, bottom: 6, right: 4)
        field.setPlaceholderView()
        field.updateFont()
        field.updateHeight()
        return field
    }
    
    func updateUIView(_ field: CustomUITextField, context: Context) {
        // The UIKit mutations below fire UITextViewDelegate callbacks synchronously. Writing the
        // bindings back from inside those callbacks is "modifying state during view update", so the
        // delegate stands down while this flag is up; anything it would have written is applied by
        // reconcileSelectionAfterSwiftUIUpdate once the update call has returned.
        field.isUpdatingFromSwiftUI = true
        defer {
            field.isUpdatingFromSwiftUI = false
            field.reconcileSelectionAfterSwiftUIUpdate()
        }
        let committed = PopopxComposerMarkedText.committedText(
            field.text ?? "",
            markedRange: PopopxComposerMarkedText.markedRange(in: field)
        )
        if field.text != text && (field.markedTextRange == nil || committed != text) {
            if field.markedTextRange != nil { field.unmarkText() }
            field.text = text
            field.textAlignment = alignment(text)
            field.updateFont()
            field.updateHeight()
            field.placeholder = text.isEmpty ? placeholder : ""
        }
        if field.placeholder != placeholder {
            field.placeholder = text.isEmpty ? placeholder : ""
        }
        // Never move the caret while an input method (pinyin/candidate composition) owns the text.
        if field.markedTextRange == nil && field.selectedRange != selectedRange {
            field.applySelectedRangeFromSwiftUI(selectedRange)
        }
// This block causes delays in closing keyboard when navigating from chat view to chat list.
// It is also a candidate for iOS 26.1 freeze.
// This was added in commit below to open keyboard programmatically via a passed binding but this approach is not reliable.
// https://github.com/simplex-chat/simplex-chat/pull/6003/commits/cb666de51375623451a5e80dcf59449adc7d2a5f
//        if focused && !field.isFocused {
//            DispatchQueue.main.async {
//                if !field.isFocused {
//                    field.becomeFirstResponder()
//                }
//            }
//        }
    }
}

private func alignment(_ text: String) -> NSTextAlignment {
    isRightToLeft(text) ? .right : .left
}

class CustomUITextField: UITextView, UITextViewDelegate {
    var parent: NativeTextEditor?
    var height: Binding<CGFloat>
    var newHeight: CGFloat = 0
    var onTextChanged: (String, [UploadContent]) -> Void = { newText, image in }
    var onFocusChanged: (Bool) -> Void = { focused in }
    /// Set while SwiftUI runs `updateUIView`; the delegate must not write bindings back during it.
    var isUpdatingFromSwiftUI = false
    /// The caret UIKit applied for a user edit whose binding write-back is still queued on the main
    /// loop. While it stands, the `selectedRange` binding is the lagging side: pushing it onto the
    /// field in `updateUIView` would pull the caret back to the start after every keystroke.
    private(set) var pendingSelection: NSRange? = nil

    private let placeholderLabel: UILabel = UILabel()

    init(parent: NativeTextEditor?, height: Binding<CGFloat>) {
        self.parent = parent
        self.height = height
        super.init(frame: .zero, textContainer: nil)
    }

    var placeholder: String? {
        get { placeholderLabel.text }
        set { placeholderLabel.text = newValue }
    }
    
    required init?(coder: NSCoder) {
        fatalError("Not implemented")
    }

    // This func here needed because using frame.size.height in intrinsicContentSize while loading a screen with text (for example. when you have a draft),
    // produces incorrect height because at that point intrinsicContentSize has old value of frame.size.height even if it was set to new value right before the call
    // (who knows why...)
    func invalidateIntrinsicContentHeight(_ newHeight: CGFloat) {
        self.newHeight = newHeight
        invalidateIntrinsicContentSize()
    }

    func updateHeight() {
        let maxHeight = min(360, font!.lineHeight * 12)
        let newHeight = min(max(sizeThatFits(CGSizeMake(frame.size.width, CGFloat.greatestFiniteMagnitude)).height, NativeTextEditor.minHeight), maxHeight).rounded(.down)

        if self.newHeight != newHeight {
            frame.size = CGSizeMake(frame.size.width, newHeight)
            invalidateIntrinsicContentHeight(newHeight)
            // layoutSubviews runs inside SwiftUI's layout pass, so the binding write is deferred
            // for the same reason as the selection write; a newer height drops this queued one.
            DispatchQueue.main.async { [weak self] in
                guard let self = self, self.newHeight == newHeight else { return }
                self.height.wrappedValue = newHeight
            }
        }
    }

    func updateFont() {
        let newFont = isShortEmoji(text)
        ? (text.count < 4 ? largeEmojiUIFont : mediumEmojiUIFont)
        : UIFont.preferredFont(forTextStyle: .body)
        if font != newFont {
            font = newFont
            // force apply new font because it has problem with doing it when the field had two emojis
            if text.count == 0 {
                text = " "
                text = ""
            }
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        updateHeight()
    }

    override var intrinsicContentSize: CGSize {
        CGSizeMake(0, newHeight)
    }

    func setOnTextChangedListener(onTextChanged: @escaping (String, [UploadContent]) -> Void) {
        self.onTextChanged = onTextChanged
    }
    
    func setPlaceholderView() {
        placeholderLabel.textColor = .lightGray
        placeholderLabel.font = UIFont.preferredFont(forTextStyle: .body)
        placeholderLabel.isHidden = !text.isEmpty
        placeholderLabel.translatesAutoresizingMaskIntoConstraints = false
        addSubview(placeholderLabel)
        
        NSLayoutConstraint.activate([
            placeholderLabel.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 7),
            placeholderLabel.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -7),
            placeholderLabel.topAnchor.constraint(equalTo: topAnchor, constant: 8)
        ])
    }

    func setOnFocusChangedListener(onFocusChanged: @escaping (Bool) -> Void) {
        self.onFocusChanged = onFocusChanged
    }

    func textView(_ textView: UITextView, editMenuForTextIn range: NSRange, suggestedActions: [UIMenuElement]) -> UIMenu? {
        if !UIPasteboard.general.hasImages { return UIMenu(children: suggestedActions)}
        return UIMenu(children: suggestedActions.map { elem in
            if let elem = elem as? UIMenu {
                var actions = elem.children
                // Replacing Paste action since it allows to paste animated images too
                let pasteIndex = elem.children.firstIndex { elem in elem.debugDescription.contains("Action: paste:")}
                if let pasteIndex = pasteIndex {
                    let paste = actions[pasteIndex]
                    actions.remove(at: pasteIndex)
                    let newPaste = UIAction(title: paste.title, image: paste.image) { action in
                        var images: [UploadContent] = []
                        var totalImages = 0
                        var processed = 0
                        UIPasteboard.general.itemProviders.forEach { p in
                            if p.hasItemConformingToTypeIdentifier(UTType.data.identifier) {
                                totalImages += 1
                                p.loadFileRepresentation(forTypeIdentifier: UTType.data.identifier) { url, error in
                                    processed += 1
                                    if let url = url, let image = UploadContent.loadFromURL(url: url) {
                                        images.append(image)
                                        DispatchQueue.main.sync {
                                            self.onTextChanged(textView.text, images)
                                        }
                                    }
                                    // No images were added, just paste a text then
                                    if processed == totalImages && images.isEmpty {
                                        textView.paste(UIPasteboard.general.string)
                                    }
                                }
                            }
                        }
                    }
                    actions.insert(newPaste, at: 0)
                }
                return UIMenu(title: elem.title, subtitle: elem.subtitle, image: elem.image, identifier: elem.identifier, options: elem.options, children: actions)
            } else {
                return elem
            }
        })
    }

    func textViewDidChange(_ textView: UITextView) {
        guard !isUpdatingFromSwiftUI else { return }
        placeholderLabel.isHidden = !text.isEmpty
        if let markedRange = PopopxComposerMarkedText.markedRange(in: textView) {
            let committed = PopopxComposerMarkedText.committedText(textView.text ?? "", markedRange: markedRange)
            if let parent, parent.text != committed {
                onTextChanged(committed, [])
            }
            return
        }
        var images: [UploadContent] = []
        var rangeDiff = 0
        let newAttributedText = NSMutableAttributedString(attributedString: textView.attributedText)
        textView.attributedText.enumerateAttribute(
            NSAttributedString.Key.attachment,
            in: NSRange(location: 0, length: textView.attributedText.length),
            options: [],
            using: { value, range, _ in
                if let attachment = (value as? NSTextAttachment)?.fileWrapper?.regularFileContents {
                    do {
                        images.append(.animatedImage(image: try UIImage(gifData: attachment)))
                    } catch {
                        if let img = (value as? NSTextAttachment)?.image {
                            images.append(.simpleImage(image: img))
                        }
                    }
                    newAttributedText.replaceCharacters(in: NSMakeRange(range.location - rangeDiff, range.length), with: "")
                    rangeDiff += range.length
                }
            }
        )
        if textView.attributedText != newAttributedText {
            textView.attributedText = newAttributedText
        }
        onTextChanged(textView.text, images)
    }
    
    func textViewDidBeginEditing(_ textView: UITextView) {
        onFocusChanged(true)
        updateSelectedRange(textView)
    }
    
    func textViewDidEndEditing(_ textView: UITextView) {
        onFocusChanged(false)
        updateSelectedRange(textView)
    }
    
    func textViewDidChangeSelection(_ textView: UITextView) {
        updateSelectedRange(textView)
    }
    
    @discardableResult
    override func resignFirstResponder() -> Bool {
        if let markedRange = PopopxComposerMarkedText.markedRange(in: self) {
            let committed = PopopxComposerMarkedText.committedText(text ?? "", markedRange: markedRange)
            let wasUpdating = isUpdatingFromSwiftUI
            isUpdatingFromSwiftUI = true
            unmarkText()
            if text != committed { text = committed }
            isUpdatingFromSwiftUI = wasUpdating
            updateHeight()
            placeholderLabel.isHidden = !committed.isEmpty
            if !wasUpdating, let parent, parent.text != committed {
                onTextChanged(committed, [])
            }
        }
        return super.resignFirstResponder()
    }

    private func updateSelectedRange(_ textView: UITextView) {
        // UIKit delivers selection callbacks from inside SwiftUI's own update/layout pass too
        // (programmatic text or caret assignment), where writing the binding synchronously is
        // "modifying state during view update". Defer to the next main-loop turn, and drop the
        // write when the caret or the binding has moved on by the time it runs.
        if isUpdatingFromSwiftUI { return }
        let actual = textView.selectedRange
        guard parent?.selectedRange != actual else {
            if pendingSelection == actual { pendingSelection = nil }
            return
        }
        pendingSelection = actual
        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.selectedRange == actual else { return }
            if self.pendingSelection == actual { self.pendingSelection = nil }
            guard let parent = self.parent, parent.selectedRange != actual else { return }
            parent.selectedRange = actual
        }
    }

    /// `updateUIView`'s caret push. A binding that still trails the caret by the queued write-back
    /// (`pendingSelection == selectedRange`) is an echo of the last keystroke, not an instruction:
    /// pushing it back would reset the caret to where it was before the edit.
    func applySelectedRangeFromSwiftUI(_ range: NSRange) {
        guard markedTextRange == nil else { return }
        if selectedRange == range {
            if pendingSelection == range { pendingSelection = nil }
            return
        }
        if pendingSelection == selectedRange { return }
        pendingSelection = nil
        selectedRange = range
    }

    /// UIKit clamps a selection the new text can no longer hold (external clear, draft injection),
    /// and the delegate's write-back was suppressed by `isUpdatingFromSwiftUI`. Adopt what UIKit
    /// actually applied - deferred, so the binding write never lands inside the update cycle, and
    /// only while nothing newer has moved the caret or the binding since.
    func reconcileSelectionAfterSwiftUIUpdate() {
        let actual = selectedRange
        guard let parent = parent, parent.selectedRange != actual else { return }
        pendingSelection = actual
        DispatchQueue.main.async { [weak self] in
            guard let self = self, self.selectedRange == actual else { return }
            if self.pendingSelection == actual { self.pendingSelection = nil }
            guard let parent = self.parent, parent.selectedRange != actual else { return }
            parent.selectedRange = actual
        }
    }
}

struct NativeTextEditor_Previews: PreviewProvider{
    static var previews: some View {
        NativeTextEditor(
            text: Binding.constant("Hello, world!"),
            disableEditing: Binding.constant(false),
            height: Binding.constant(100),
            focused: Binding.constant(false),
            lastUnfocusedDate: Binding.constant(previewDate),
            placeholder: Binding.constant("Placeholder"),
            selectedRange: Binding.constant(NSRange(location: 0, length: 0)),
            onImagesAdded: { _ in }
        )
        .fixedSize(horizontal: false, vertical: true)
    }
}
