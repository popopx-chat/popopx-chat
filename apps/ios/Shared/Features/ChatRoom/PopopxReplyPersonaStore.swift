//
//  PopopxReplyPersonaStore.swift
//  POPOPX (iOS)
//
//  Per-conversation reply personas: eleven built-in relationship presets, an unlimited
//  on-device library of user templates, and one binding per conversation (by contactId, the
//  same key the whitelist and per-chat overrides use — a contact's chatId moves with its
//  remote host, so it cannot be the stable identity here).
//
//  Privacy contract: everything is plaintext JSON in UserDefaults on this phone. No persona,
//  name or instruction is ever read by anything that can reach the network; the only consumer
//  is the prompt composer, whose output goes to the on-device ladder.
//
//  Prompt-injection contract: preset instructions are fixed English constants (ruling R6 —
//  display names localize, instructions do not); user text is clamped (name 40 / instruction
//  400 characters) and flattened to one line with record separators stripped before it can
//  enter a prompt, so a pasted blob cannot forge a new rule line.
//

import SwiftUI

// MARK: - Sanitizer

enum PopopxReplyPersonaSanitizer {
    static let nameLimit = 40
    static let instructionLimit = 400

    /// One line, no record separators. C0 controls (record/group/unit separators included) and
    /// line breaks become spaces, then whitespace runs collapse — the injected persona is
    /// guaranteed to stay exactly one prompt line.
    static func oneLine(_ text: String) -> String {
        var scalars = String.UnicodeScalarView()
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x00...0x08, 0x0B, 0x0C, 0x0E...0x1F:
                scalars.append(" ")
            default:
                scalars.append(scalar)
            }
        }
        return String(scalars)
            .split(whereSeparator: \.isWhitespace)
            .joined(separator: " ")
    }

    static func clamped(_ text: String, limit: Int) -> String {
        let line = oneLine(text)
        return line.count > limit ? String(line.prefix(limit)) : line
    }
}

// MARK: - Presets

/// The eleven built-in relationship presets. `instruction` is fixed English on purpose: it is
/// the prompt language, not the display language (ruling R6). `displayName` is localized into
/// every shipped locale.
enum PopopxReplyPersonaPreset: String, CaseIterable, Identifiable, Sendable {
    case general
    case leader
    case colleague
    case classmate
    case friend
    case family
    case boyfriend
    case girlfriend
    case client
    case agent
    case merchant

    var id: String { rawValue }

    var displayName: String {
        switch self {
        case .general: NSLocalizedString("General", comment: "reply persona name")
        case .leader: NSLocalizedString("Leader", comment: "reply persona name")
        case .colleague: NSLocalizedString("Colleague", comment: "reply persona name")
        case .classmate: NSLocalizedString("Classmate", comment: "reply persona name")
        case .friend: NSLocalizedString("Friend", comment: "reply persona name")
        case .family: NSLocalizedString("Family", comment: "reply persona name")
        case .boyfriend: NSLocalizedString("Boyfriend", comment: "reply persona name")
        case .girlfriend: NSLocalizedString("Girlfriend", comment: "reply persona name")
        case .client: NSLocalizedString("Client", comment: "reply persona name")
        case .agent: NSLocalizedString("Agent", comment: "reply persona name")
        case .merchant: NSLocalizedString("Merchant", comment: "reply persona name")
        }
    }

    var instruction: String {
        switch self {
        case .general:
            "Default everyday tone: natural and appropriate; keep replies brief and clear."
        case .leader:
            "Respectful supervisor tone: report clearly and lead with the key point and the next step; respond positively and never sound evasive or dodge a task."
        case .colleague:
            "Polite, professional coworker tone: efficient and concise; stick to business and keep personal chit-chat out."
        case .classmate:
            "Familiar, easygoing classmate tone: relaxed and informal, light humor is welcome; never stiff or distant."
        case .friend:
            "Relaxed, colloquial friend tone: natural and warm, close but not clingy; never stiff or formal."
        case .family:
            "Warm family tone: caring, patient and attentive; keep it rooted in everyday life."
        case .boyfriend:
            "Close, affectionate boyfriend tone: natural intimacy; balance playful sweetness with thoughtfulness and always give emotional support."
        case .girlfriend:
            "Gentle, caring girlfriend tone: tender and patient; mind the details and always respond to the other person's feelings."
        case .client:
            "Warm, respectful client tone: rigorous and considerate; never promise prices, delivery dates or anything the owner has not committed to."
        case .agent:
            "Polite, restrained broker tone: state the request clearly and protect the owner's side; never reveal the owner's privacy, budget or bottom line."
        case .merchant:
            "Direct, efficient merchant tone: focus on time, price and order details; confirm specifics instead of small talk."
        }
    }
}

// MARK: - Templates

struct PopopxReplyPersonaTemplate: Codable, Equatable, Identifiable, Sendable {
    let id: String
    var name: String
    var instruction: String
}

// MARK: - Binding

/// One conversation's persona. Encoded as `p:` (built-in preset), `t:` (saved template id) or
/// `x:` (one-off text typed in that chat) so the whole map round-trips through one JSON blob.
enum PopopxReplyPersonaBinding: Equatable, Sendable {
    case preset(PopopxReplyPersonaPreset)
    case template(String)
    case customText(String)

    var encoded: String {
        switch self {
        case let .preset(preset): "p:" + preset.rawValue
        case let .template(id): "t:" + id
        case let .customText(text): "x:" + text
        }
    }

    static func decode(_ raw: String) -> PopopxReplyPersonaBinding? {
        if raw.hasPrefix("p:") {
            return PopopxReplyPersonaPreset(rawValue: String(raw.dropFirst(2))).map(Self.preset)
        }
        if raw.hasPrefix("t:") {
            let id = String(raw.dropFirst(2))
            return id.isEmpty ? nil : .template(id)
        }
        if raw.hasPrefix("x:") {
            return .customText(String(raw.dropFirst(2)))
        }
        return nil
    }
}

// MARK: - Resolution

/// What one conversation's drafts will actually carry: the display name for the capsule and the
/// one-line instruction for the prompt. Always non-empty — an unbound chat resolves to General.
struct PopopxReplyPersonaResolution: Equatable, Sendable {
    enum Source: Equatable, Sendable {
        case preset(PopopxReplyPersonaPreset)
        case template(PopopxReplyPersonaTemplate)
        case customText(String)
    }

    let source: Source
    let displayName: String
    let instruction: String

    static func forPreset(_ preset: PopopxReplyPersonaPreset) -> Self {
        .init(source: .preset(preset), displayName: preset.displayName, instruction: preset.instruction)
    }
}

// MARK: - Store

@MainActor
final class PopopxReplyPersonaStore: ObservableObject {
    static let shared = PopopxReplyPersonaStore()

    static let templatesKey = "popopx.replypersona.templates.v1"
    static let bindingsKey = "popopx.replypersona.bindings.v1"

    @Published private(set) var templates: [PopopxReplyPersonaTemplate] {
        didSet { Self.saveTemplates(templates, to: defaults) }
    }

    /// `contactId` (decimal string) → encoded binding. Contact-keyed on purpose, matching the
    /// whitelist/override precedent: chatId changes with the contact's remote host.
    @Published private(set) var bindings: [String: String] {
        didSet { Self.saveBindings(bindings, to: defaults) }
    }

    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        templates = Self.loadTemplates(from: defaults)
        bindings = Self.loadBindings(from: defaults)
    }

    // MARK: Persistence

    static func loadTemplates(from defaults: UserDefaults) -> [PopopxReplyPersonaTemplate] {
        guard let data = defaults.data(forKey: templatesKey),
              let decoded = try? JSONDecoder().decode([PopopxReplyPersonaTemplate].self, from: data)
        else { return [] }
        return decoded
    }

    static func saveTemplates(_ templates: [PopopxReplyPersonaTemplate], to defaults: UserDefaults) {
        guard let data = try? JSONEncoder().encode(templates) else { return }
        defaults.set(data, forKey: templatesKey)
    }

    static func loadBindings(from defaults: UserDefaults) -> [String: String] {
        guard let data = defaults.data(forKey: bindingsKey),
              let decoded = try? JSONDecoder().decode([String: String].self, from: data)
        else { return [:] }
        return decoded
    }

    static func saveBindings(_ bindings: [String: String], to defaults: UserDefaults) {
        guard let data = try? JSONEncoder().encode(bindings) else { return }
        defaults.set(data, forKey: bindingsKey)
    }

    // MARK: Template CRUD

    @discardableResult
    func addTemplate(name: String, instruction: String) -> PopopxReplyPersonaTemplate? {
        let cleanName = PopopxReplyPersonaSanitizer.clamped(name, limit: PopopxReplyPersonaSanitizer.nameLimit)
        let cleanInstruction = PopopxReplyPersonaSanitizer.clamped(instruction, limit: PopopxReplyPersonaSanitizer.instructionLimit)
        guard !cleanName.isEmpty, !cleanInstruction.isEmpty else { return nil }
        let template = PopopxReplyPersonaTemplate(
            id: UUID().uuidString,
            name: cleanName,
            instruction: cleanInstruction
        )
        templates.append(template)
        return template
    }

    func updateTemplate(id: String, name: String, instruction: String) {
        guard let index = templates.firstIndex(where: { $0.id == id }) else { return }
        let cleanName = PopopxReplyPersonaSanitizer.clamped(name, limit: PopopxReplyPersonaSanitizer.nameLimit)
        let cleanInstruction = PopopxReplyPersonaSanitizer.clamped(instruction, limit: PopopxReplyPersonaSanitizer.instructionLimit)
        guard !cleanName.isEmpty, !cleanInstruction.isEmpty else { return }
        templates[index].name = cleanName
        templates[index].instruction = cleanInstruction
    }

    /// Deleting a template also sweeps every conversation bound to it — a binding must never
    /// outlive its row, or those chats would silently fall back mid-conversation.
    func deleteTemplate(id: String) {
        templates.removeAll { $0.id == id }
        let encoded = PopopxReplyPersonaBinding.template(id).encoded
        bindings = bindings.filter { $0.value != encoded }
    }

    /// One-tap copy of a built-in preset into an editable template — the starting point for
    /// "duplicate and extend".
    @discardableResult
    func duplicate(_ preset: PopopxReplyPersonaPreset) -> PopopxReplyPersonaTemplate? {
        let name = String(
            format: NSLocalizedString("%@ copy", comment: "duplicated reply persona default name"),
            preset.displayName
        )
        return addTemplate(name: name, instruction: preset.instruction)
    }

    // MARK: Bindings

    func binding(for contactId: Int64) -> PopopxReplyPersonaBinding? {
        bindings[String(contactId)].flatMap(PopopxReplyPersonaBinding.decode)
    }

    func setBinding(_ binding: PopopxReplyPersonaBinding?, for contactId: Int64) {
        bindings[String(contactId)] = binding?.encoded
    }

    /// The effective persona. Unbound, dangling template ids and empty text all fall back to
    /// General, so every draft path can rely on a non-empty instruction.
    func resolution(for contactId: Int64) -> PopopxReplyPersonaResolution {
        guard let binding = binding(for: contactId) else { return .forPreset(.general) }
        switch binding {
        case let .preset(preset):
            return .forPreset(preset)
        case let .template(id):
            guard let template = templates.first(where: { $0.id == id }) else {
                return .forPreset(.general)
            }
            let clean = PopopxReplyPersonaSanitizer.clamped(
                template.instruction,
                limit: PopopxReplyPersonaSanitizer.instructionLimit
            )
            guard !clean.isEmpty else { return .forPreset(.general) }
            return .init(source: .template(template), displayName: template.name, instruction: clean)
        case let .customText(text):
            let clean = PopopxReplyPersonaSanitizer.clamped(
                text,
                limit: PopopxReplyPersonaSanitizer.instructionLimit
            )
            guard !clean.isEmpty else { return .forPreset(.general) }
            return .init(source: .customText(clean), displayName: clean, instruction: clean)
        }
    }

    func instruction(for contactId: Int64) -> String {
        resolution(for: contactId).instruction
    }

    func displayName(for contactId: Int64) -> String {
        resolution(for: contactId).displayName
    }
}

// MARK: - Copy

enum PopopxReplyPersonaCopy {
    static let title = NSLocalizedString("Reply persona", comment: "reply persona page and card title")
    static let managerTitle = NSLocalizedString("Reply persona and tone", comment: "reply persona manager title")
    static let subtitle = NSLocalizedString("Every conversation can use its own persona.", comment: "reply persona card subtitle")
    static let builtIn = NSLocalizedString("Built-in personas", comment: "reply persona section")
    static let mine = NSLocalizedString("My personas", comment: "reply persona section")
    static let thisChatOnly = NSLocalizedString("This chat only", comment: "reply persona section")
    static let adhocPlaceholder = NSLocalizedString("One-off instruction for this chat…", comment: "reply persona ad-hoc field")
    static let applyToChat = NSLocalizedString("Apply to this chat", comment: "reply persona ad-hoc action")
    static let nameLabel = NSLocalizedString("Persona name", comment: "reply persona editor field")
    static let instructionLabel = NSLocalizedString("Tone and boundaries", comment: "reply persona editor field")
    static let addPersona = NSLocalizedString("Add persona", comment: "reply persona editor title")
    static let editPersona = NSLocalizedString("Edit persona", comment: "reply persona editor title")
    static let emptyMine = NSLocalizedString(
        "No custom personas yet. Start from a built-in one, or create your own.",
        comment: "reply persona empty state"
    )
    static let privacyFooter = NSLocalizedString(
        "Personas are stored on this phone only and shape drafts; nothing leaves the device.",
        comment: "reply persona privacy footer"
    )
    static let save = NSLocalizedString("Save", comment: "reply persona editor action")
    static let cancel = NSLocalizedString("Cancel", comment: "reply persona sheet dismissal")
    static let delete = NSLocalizedString("Delete", comment: "reply persona row action")

    static func capsule(_ name: String) -> String {
        String(format: NSLocalizedString("Persona: %@", comment: "reply persona capsule"), name)
    }

    static func duplicateName(_ base: String) -> String {
        String(format: NSLocalizedString("%@ copy", comment: "duplicated reply persona default name"), base)
    }
}

// MARK: - Capsule

/// The current chat's persona, one tap from the picker. Mounted in the whisper bar (and in the
/// assistant conversation sheet) — the label names the persona drafts in this chat will use.
struct PopopxReplyPersonaCapsule: View {
    @ObservedObject private var store: PopopxReplyPersonaStore
    let contactId: Int64
    @State private var showsPicker = false

    @MainActor
    init(contactId: Int64, store: PopopxReplyPersonaStore? = nil) {
        self.contactId = contactId
        _store = ObservedObject(wrappedValue: store ?? .shared)
    }

    var body: some View {
        Button {
            showsPicker = true
        } label: {
            HStack(spacing: PopopxMetrics.space2XS) {
                Image(systemName: "person.crop.circle")
                    .font(PopopxType.caption)
                    .accessibilityHidden(true)
                Text(PopopxReplyPersonaCopy.capsule(store.displayName(for: contactId)))
                    .font(PopopxType.caption)
                    .lineLimit(1)
                Image(systemName: "chevron.down")
                    .font(.system(size: 9, weight: .semibold))
                    .accessibilityHidden(true)
            }
            .foregroundStyle(PopopxPalette.labelSecondary)
            .padding(.horizontal, PopopxMetrics.spaceS)
            .padding(.vertical, PopopxMetrics.space2XS)
            .background(PopopxPalette.cardHigh, in: .capsule)
            .overlay(
                Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .contentShape(Capsule())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .accessibilityLabel(PopopxReplyPersonaCopy.capsule(store.displayName(for: contactId)))
        .sheet(isPresented: $showsPicker) {
            PopopxReplyPersonaSheet(contactId: contactId)
        }
    }
}

// MARK: - Picker sheet

/// The in-chat picker: all eleven presets, every saved template, and a free one-off line that
/// applies to the next draft in this conversation immediately.
struct PopopxReplyPersonaSheet: View {
    @ObservedObject private var store: PopopxReplyPersonaStore
    let contactId: Int64
    @Environment(\.dismiss) private var dismiss
    @State private var adhoc = ""

    @MainActor
    init(contactId: Int64, store: PopopxReplyPersonaStore? = nil) {
        self.contactId = contactId
        _store = ObservedObject(wrappedValue: store ?? .shared)
    }

    private var current: PopopxReplyPersonaResolution { store.resolution(for: contactId) }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(PopopxReplyPersonaPreset.allCases) { preset in
                        row(
                            name: preset.displayName,
                            instruction: preset.instruction,
                            checked: isSelected(preset)
                        ) {
                            store.setBinding(.preset(preset), for: contactId)
                            PopopxHaptics.selection()
                        }
                    }
                } header: {
                    Text(PopopxReplyPersonaCopy.builtIn)
                }

                Section {
                    if store.templates.isEmpty {
                        Text(PopopxReplyPersonaCopy.emptyMine)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    }
                    ForEach(store.templates) { template in
                        row(
                            name: template.name,
                            instruction: template.instruction,
                            checked: isSelected(template)
                        ) {
                            store.setBinding(.template(template.id), for: contactId)
                            PopopxHaptics.selection()
                        }
                    }
                    .onDelete { offsets in
                        for index in offsets {
                            store.deleteTemplate(id: store.templates[index].id)
                        }
                    }
                    NavigationLink {
                        PopopxReplyPersonaEditorView(template: nil)
                    } label: {
                        Label(PopopxReplyPersonaCopy.addPersona, systemImage: "plus")
                            .font(PopopxType.body)
                    }
                } header: {
                    Text(PopopxReplyPersonaCopy.mine)
                }

                Section {
                    TextField(PopopxReplyPersonaCopy.adhocPlaceholder, text: $adhoc, axis: .vertical)
                        .font(PopopxType.body)
                        .lineLimit(1...3)
                    Button(PopopxReplyPersonaCopy.applyToChat) {
                        let text = adhoc
                        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            store.setBinding(nil, for: contactId)
                        } else {
                            store.setBinding(.customText(text), for: contactId)
                        }
                        adhoc = ""
                        PopopxHaptics.impact(.light)
                    }
                    .font(PopopxType.emphasis)
                } header: {
                    Text(PopopxReplyPersonaCopy.thisChatOnly)
                } footer: {
                    Text(PopopxReplyPersonaCopy.privacyFooter)
                }
            }
            .navigationTitle(PopopxReplyPersonaCopy.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(PopopxReplyPersonaCopy.cancel) { dismiss() }
                }
            }
            .onAppear {
                if case let .customText(text) = current.source { adhoc = text }
            }
        }
    }

    private func isSelected(_ preset: PopopxReplyPersonaPreset) -> Bool {
        if case let .preset(active) = current.source { return active == preset }
        return false
    }

    private func isSelected(_ template: PopopxReplyPersonaTemplate) -> Bool {
        if case let .template(active) = current.source { return active.id == template.id }
        return false
    }

    private func row(
        name: String,
        instruction: String,
        checked: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: name)
                        .font(PopopxType.body)
                        .foregroundStyle(PopopxPalette.label)
                    Text(verbatim: instruction)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
                if checked {
                    Image(systemName: "checkmark")
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.brand)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Manager

/// Discover → Local AI engines: the centralized library. Built-ins are read-only (the copy
/// button starts a template from one); templates add, edit and delete freely.
struct PopopxReplyPersonaManagerView: View {
    @ObservedObject private var store: PopopxReplyPersonaStore

    @MainActor
    init(store: PopopxReplyPersonaStore? = nil) {
        _store = ObservedObject(wrappedValue: store ?? .shared)
    }

    var body: some View {
        List {
            Section {
                if store.templates.isEmpty {
                    Text(PopopxReplyPersonaCopy.emptyMine)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
                ForEach(store.templates) { template in
                    NavigationLink {
                        PopopxReplyPersonaEditorView(template: template)
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(verbatim: template.name)
                                .font(PopopxType.body)
                                .foregroundStyle(PopopxPalette.label)
                            Text(verbatim: template.instruction)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .lineLimit(2)
                        }
                    }
                }
                .onDelete { offsets in
                    for index in offsets {
                        store.deleteTemplate(id: store.templates[index].id)
                    }
                }
                NavigationLink {
                    PopopxReplyPersonaEditorView(template: nil)
                } label: {
                    Label(PopopxReplyPersonaCopy.addPersona, systemImage: "plus")
                        .font(PopopxType.body)
                }
            } header: {
                Text(PopopxReplyPersonaCopy.mine)
            }

            Section {
                ForEach(PopopxReplyPersonaPreset.allCases) { preset in
                    HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(verbatim: preset.displayName)
                                .font(PopopxType.body)
                                .foregroundStyle(PopopxPalette.label)
                            Text(verbatim: preset.instruction)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        Spacer(minLength: 0)
                        Button {
                            store.duplicate(preset)
                            PopopxHaptics.impact(.light)
                        } label: {
                            Image(systemName: "plus.square.on.square")
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
                        .accessibilityLabel(PopopxReplyPersonaCopy.duplicateName(preset.displayName))
                    }
                }
            } header: {
                Text(PopopxReplyPersonaCopy.builtIn)
            }

            Section {
                Text(PopopxReplyPersonaCopy.privacyFooter)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
        }
        .navigationTitle(PopopxReplyPersonaCopy.managerTitle)
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - Editor

/// Add or edit one template. Saving clamps and sanitizes through the store; an emptied field
/// refuses to save rather than writing a blank persona.
struct PopopxReplyPersonaEditorView: View {
    @ObservedObject private var store: PopopxReplyPersonaStore
    private let existingId: String?
    @State private var name: String
    @State private var instruction: String
    @Environment(\.dismiss) private var dismiss

    @MainActor
    init(template: PopopxReplyPersonaTemplate?, store: PopopxReplyPersonaStore? = nil) {
        _store = ObservedObject(wrappedValue: store ?? .shared)
        existingId = template?.id
        _name = State(initialValue: template?.name ?? "")
        _instruction = State(initialValue: template?.instruction ?? "")
    }

    private var isValid: Bool {
        !PopopxReplyPersonaSanitizer.oneLine(name).isEmpty
            && !PopopxReplyPersonaSanitizer.oneLine(instruction).isEmpty
    }

    var body: some View {
        Form {
            Section {
                TextField(PopopxReplyPersonaCopy.nameLabel, text: $name)
                    .font(PopopxType.body)
            } header: {
                Text(PopopxReplyPersonaCopy.nameLabel)
            }
            Section {
                TextEditor(text: $instruction)
                    .font(PopopxType.body)
                    .frame(minHeight: 120)
            } header: {
                Text(PopopxReplyPersonaCopy.instructionLabel)
            } footer: {
                Text(PopopxReplyPersonaCopy.privacyFooter)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
        }
        .navigationTitle(existingId == nil ? PopopxReplyPersonaCopy.addPersona : PopopxReplyPersonaCopy.editPersona)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button(PopopxReplyPersonaCopy.save) { save() }
                    .disabled(!isValid)
            }
        }
    }

    private func save() {
        if let existingId {
            store.updateTemplate(id: existingId, name: name, instruction: instruction)
        } else {
            store.addTemplate(name: name, instruction: instruction)
        }
        dismiss()
    }
}
