import XCTest
@testable import POPOPX

// MARK: - Store

/// Pins the persona library's storage contract: eleven complete presets, plaintext-JSON
/// persistence per UserDefaults suite, the per-conversation binding map (preset / template /
/// one-off text), delete-cascade, dangling-template fallback and the sanitizer that keeps user
/// text one line.
@MainActor
final class PopopxReplyPersonaStoreTests: XCTestCase {

    private var suite: String!
    private var defaults: UserDefaults!

    override func setUp() async throws {
        suite = "popopx.replypersona.tests.\(UUID().uuidString)"
        defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suite)
    }

    private func makeStore() -> PopopxReplyPersonaStore {
        PopopxReplyPersonaStore(defaults: defaults)
    }

    func testElevenPresetsAreComplete() {
        let expected: [PopopxReplyPersonaPreset] = [
            .general, .leader, .colleague, .classmate, .friend, .family,
            .boyfriend, .girlfriend, .client, .agent, .merchant,
        ]
        XCTAssertEqual(PopopxReplyPersonaPreset.allCases, expected)
        for preset in PopopxReplyPersonaPreset.allCases {
            XCTAssertFalse(preset.instruction.isEmpty, "\(preset.rawValue) needs a style instruction")
            XCTAssertFalse(preset.displayName.isEmpty, "\(preset.rawValue) needs a display name")
        }
    }

    func testUnboundConversationResolvesToGeneral() {
        let store = makeStore()
        let resolution = store.resolution(for: 7)
        XCTAssertEqual(resolution.source, .preset(.general))
        XCTAssertEqual(resolution.instruction, PopopxReplyPersonaPreset.general.instruction)
        XCTAssertEqual(store.instruction(for: 7), PopopxReplyPersonaPreset.general.instruction)
    }

    func testBindingEncodingRoundTrips() {
        let pairs: [(PopopxReplyPersonaBinding, String)] = [
            (.preset(.leader), "p:leader"),
            (.template("ABC"), "t:ABC"),
            (.customText("只聊项目进度"), "x:只聊项目进度"),
        ]
        for (binding, raw) in pairs {
            XCTAssertEqual(binding.encoded, raw)
            XCTAssertEqual(PopopxReplyPersonaBinding.decode(raw), binding)
        }
        XCTAssertNil(PopopxReplyPersonaBinding.decode("q:junk"))
        XCTAssertNil(PopopxReplyPersonaBinding.decode("p:nobody"))
        XCTAssertNil(PopopxReplyPersonaBinding.decode("t:"))
    }

    func testTemplatePersistsAcrossInstancesAndStripsSeparators() {
        let store = makeStore()
        let template = store.addTemplate(
            name: "  项目搭档 ",
            instruction: "只谈项目进度，\u{1C}周末不接电话 \n 不聊私事"
        )
        guard let template else { return XCTFail("a filled template must be saved") }
        XCTAssertEqual(template.name, "项目搭档")
        XCTAssertEqual(template.instruction, "只谈项目进度， 周末不接电话 不聊私事")
        XCTAssertFalse(template.instruction.contains("\u{1C}"))
        XCTAssertFalse(template.instruction.contains("\n"))

        let reloaded = makeStore()
        XCTAssertEqual(reloaded.templates, [template])
    }

    func testUpdateTemplateRewritesAndPersists() {
        let store = makeStore()
        guard let template = store.addTemplate(name: "旧名", instruction: "旧指令") else {
            return XCTFail("setup template missing")
        }
        store.updateTemplate(id: template.id, name: "新名", instruction: "新指令")
        XCTAssertEqual(store.templates.first?.name, "新名")
        XCTAssertEqual(store.templates.first?.instruction, "新指令")
        XCTAssertEqual(store.templates.count, 1)
        XCTAssertEqual(makeStore().templates.first?.instruction, "新指令")
    }

    func testDuplicateCopiesAPresetIntoAnEditableTemplate() {
        let store = makeStore()
        let copy = store.duplicate(.leader)
        XCTAssertEqual(copy?.name, PopopxReplyPersonaCopy.duplicateName(PopopxReplyPersonaPreset.leader.displayName))
        XCTAssertEqual(copy?.instruction, PopopxReplyPersonaPreset.leader.instruction)
        XCTAssertEqual(store.templates.count, 1)
    }

    func testDeleteTemplateCascadesItsBindingsOnly() {
        let store = makeStore()
        guard let template = store.addTemplate(name: "甲方", instruction: "正式报价语气") else {
            return XCTFail("setup template missing")
        }
        store.setBinding(.template(template.id), for: 1)
        store.setBinding(.template(template.id), for: 2)
        store.setBinding(.preset(.friend), for: 3)

        store.deleteTemplate(id: template.id)
        XCTAssertTrue(store.templates.isEmpty)
        XCTAssertEqual(store.resolution(for: 1).source, .preset(.general))
        XCTAssertEqual(store.resolution(for: 2).source, .preset(.general))
        XCTAssertEqual(store.resolution(for: 3).source, .preset(.friend))

        let reloaded = makeStore()
        XCTAssertNil(reloaded.binding(for: 1), "the sweep must persist")
        XCTAssertEqual(reloaded.binding(for: 3), .preset(.friend))
    }

    func testSanitizerClampsAndFlattensToOneLine() {
        let longName = String(repeating: "a", count: 80)
        XCTAssertEqual(
            PopopxReplyPersonaSanitizer.clamped(longName, limit: PopopxReplyPersonaSanitizer.nameLimit).count,
            PopopxReplyPersonaSanitizer.nameLimit
        )
        let longInstruction = String(repeating: "很长", count: 300)
        XCTAssertEqual(
            PopopxReplyPersonaSanitizer.clamped(longInstruction, limit: PopopxReplyPersonaSanitizer.instructionLimit).count,
            PopopxReplyPersonaSanitizer.instructionLimit
        )
        XCTAssertEqual(PopopxReplyPersonaSanitizer.oneLine("a \n\t b"), "a b")
        XCTAssertEqual(PopopxReplyPersonaSanitizer.oneLine("规则一\u{1C}规则二\u{1E}规则三"), "规则一 规则二 规则三")
    }

    func testDanglingTemplateBindingFallsBackToGeneral() throws {
        let data = try JSONEncoder().encode(["7": "t:missing"])
        defaults.set(data, forKey: PopopxReplyPersonaStore.bindingsKey)
        let store = makeStore()
        XCTAssertEqual(store.binding(for: 7), .template("missing"))
        XCTAssertEqual(store.resolution(for: 7).source, .preset(.general))
    }

    func testCustomTextBindingResolvesForTheCapsuleAndPrompt() {
        let store = makeStore()
        store.setBinding(.customText("只聊项目进度，周末不接电话"), for: 9)
        let resolution = store.resolution(for: 9)
        XCTAssertEqual(resolution.instruction, "只聊项目进度，周末不接电话")
        XCTAssertEqual(resolution.displayName, "只聊项目进度，周末不接电话")
        XCTAssertEqual(store.displayName(for: 9), "只聊项目进度，周末不接电话")
    }

    func testBlankCustomTextFallsBackToGeneral() throws {
        let data = try JSONEncoder().encode(["9": "x:   "])
        defaults.set(data, forKey: PopopxReplyPersonaStore.bindingsKey)
        let store = makeStore()
        XCTAssertEqual(store.resolution(for: 9).source, .preset(.general))
    }
}

// MARK: - Prompt

@MainActor
private final class PopopxPersonaCapture {
    var observed: [String?] = []
}

/// Pins where the persona lands in both prompt pipelines: one line, directly below the identity
/// anchor in the auto-reply prompt and between instructions and the clock line in the whisper
/// prompt — with the clock, the anti-repetition rule and the owner anchor untouched.
@MainActor
final class PopopxReplyPersonaPromptTests: XCTestCase {

    private var suite: String!
    private var defaults: UserDefaults!

    override func setUp() async throws {
        suite = "popopx.replypersona.prompt.\(UUID().uuidString)"
        defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suite)
    }

    private func fixedNow() -> Date {
        Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 10, hour: 17, minute: 39))!
    }

    func testPersonaLandsDirectlyBelowTheIdentityAnchor() throws {
        let prompt = PopopxAutoReplyComposer.prompt(
            incoming: "明天有空喝茶吗",
            history: [PopopxAutoReplyHistoryLine(text: "在吗", fromOwner: false)],
            settings: PopopxAutoReplySettings(),
            personaInstruction: "LEADER-INSTRUCTION",
            now: fixedNow()
        )
        let lines = prompt.components(separatedBy: "\n")
        let identity = try XCTUnwrap(lines.firstIndex(where: { $0.contains("You are the owner's private messaging assistant") }))
        let persona = try XCTUnwrap(lines.firstIndex(where: { $0.hasPrefix("当前会话的回复角色（语气与边界必须遵守）：") }))
        XCTAssertEqual(persona, identity + 1, "the persona must bind before any other rule line")
        XCTAssertTrue(lines[persona].hasSuffix("LEADER-INSTRUCTION"))
        XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.timeContextLine(now: fixedNow())))
        XCTAssertTrue(prompt.contains("Never repeat, paraphrase or mimic"))
        XCTAssertTrue(prompt.hasSuffix(PopopxAutoReplyComposer.ownerAnchorTag))
        XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.contactTag))
    }

    func testWithoutPersonaTheRoleLineDirectlyFollowsTheIdentity() throws {
        let settings = PopopxAutoReplySettings()
        let prompt = PopopxAutoReplyComposer.prompt(incoming: "hi", history: [], settings: settings, now: fixedNow())
        XCTAssertFalse(prompt.contains("当前会话的回复角色"))
        let lines = prompt.components(separatedBy: "\n")
        let identity = try XCTUnwrap(lines.firstIndex(where: { $0.contains("You are the owner's private messaging assistant") }))
        XCTAssertEqual(lines[identity + 1], PopopxAutoReplyComposer.roleLine(settings.role))
    }

    func testFourConversationsCarryFourDifferentPersonas() async {
        let store = PopopxAutoReplyStore(defaults: defaults)
        var settings = PopopxAutoReplySettings()
        settings.mode = .draft
        store.settings = settings

        let personaStore = PopopxReplyPersonaStore(defaults: defaults)
        personaStore.setBinding(.preset(.leader), for: 1)
        personaStore.setBinding(.preset(.boyfriend), for: 2)
        personaStore.setBinding(.preset(.girlfriend), for: 3)
        personaStore.setBinding(.customText("只聊项目进度，周末不接电话"), for: 4)

        let capture = PopopxPersonaCapture()
        let coordinator = PopopxAutoReplyCoordinator(
            store: store,
            defaults: defaults,
            now: { Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: 10, hour: 17, minute: 39))! },
            facts: { _ in PopopxAutoReplyChatFacts(recipientName: "张三", history: []) },
            membership: { true },
            generator: { _, _, _, _, persona, _ in
                await MainActor.run { capture.observed.append(persona) }
                return "好的，收到。"
            },
            schedule: { nil },
            persona: { contactId in personaStore.instruction(for: contactId) },
            sender: { _, _ in .sent },
            stage: { _ in }
        )

        for contactId: Int64 in [1, 2, 3, 4, 5] {
            await coordinator.handle(contactId: contactId, text: "在吗")
        }

        XCTAssertEqual(capture.observed.count, 5)
        XCTAssertEqual(capture.observed[0], PopopxReplyPersonaPreset.leader.instruction)
        XCTAssertEqual(capture.observed[1], PopopxReplyPersonaPreset.boyfriend.instruction)
        XCTAssertEqual(capture.observed[2], PopopxReplyPersonaPreset.girlfriend.instruction)
        XCTAssertEqual(capture.observed[3], "只聊项目进度，周末不接电话")
        XCTAssertEqual(capture.observed[4], PopopxReplyPersonaPreset.general.instruction, "an unbound chat must still carry General")
    }

    func testLeaderAndGirlfriendPromptsCarryTheirOwnStylesOnly() {
        let personaStore = PopopxReplyPersonaStore(defaults: defaults)
        personaStore.setBinding(.preset(.leader), for: 1)
        personaStore.setBinding(.preset(.girlfriend), for: 2)
        let settings = PopopxAutoReplySettings()

        let leader = PopopxAutoReplyComposer.prompt(
            incoming: "今晚吃什么？",
            history: [],
            settings: settings,
            personaInstruction: personaStore.instruction(for: 1),
            now: fixedNow()
        )
        let girlfriend = PopopxAutoReplyComposer.prompt(
            incoming: "今晚吃什么？",
            history: [],
            settings: settings,
            personaInstruction: personaStore.instruction(for: 2),
            now: fixedNow()
        )

        XCTAssertTrue(leader.contains(PopopxReplyPersonaPreset.leader.instruction))
        XCTAssertFalse(leader.contains(PopopxReplyPersonaPreset.girlfriend.instruction))
        XCTAssertTrue(girlfriend.contains(PopopxReplyPersonaPreset.girlfriend.instruction))
        XCTAssertFalse(girlfriend.contains(PopopxReplyPersonaPreset.leader.instruction))
        for prompt in [leader, girlfriend] {
            XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.timeContextLine(now: fixedNow())))
            XCTAssertTrue(prompt.contains("Never repeat, paraphrase or mimic"))
            XCTAssertTrue(prompt.hasSuffix(PopopxAutoReplyComposer.ownerAnchorTag))
        }
    }

    func testWhisperPromptSitsPersonaBeforeTheClock() throws {
        let prompt = PopopxLocalAIFreeChat.prompt(
            for: "帮我写一句问候",
            history: [],
            now: fixedNow(),
            personaInstruction: "CLIENT-INSTRUCTION"
        )
        let personaRange = try XCTUnwrap(prompt.range(of: "当前会话的回复角色（语气与边界必须遵守）：CLIENT-INSTRUCTION"))
        let clockRange = try XCTUnwrap(prompt.range(of: PopopxAutoReplyComposer.timeContextLine(now: fixedNow())))
        XCTAssertTrue(personaRange.lowerBound < clockRange.lowerBound)
        XCTAssertTrue(prompt.contains(PopopxAutoReplyComposer.ownerTag + "帮我写一句问候"))
        XCTAssertTrue(prompt.hasSuffix(PopopxAutoReplyComposer.ownerAnchorTag))
    }
}

// MARK: - Localization

/// Pins the persona surface to the shipped tables: every key resolves in all 20 shipped
/// languages, the two formats keep their single placeholder, and zh-Hans speaks Chinese.
final class PopopxReplyPersonaLocalizationTests: XCTestCase {

    private static let locales = [
        "ar", "bg", "cs", "de", "es", "fi", "fr", "hu", "it", "ja",
        "ko", "nl", "pl", "pt-BR", "ru", "th", "tr", "uk", "zh-Hans", "zh-Hant",
    ]

    private static let keys = [
        "General",
        "Leader",
        "Colleague",
        "Classmate",
        "Friend",
        "Family",
        "Boyfriend",
        "Girlfriend",
        "Client",
        "Agent",
        "Merchant",
        "Reply persona",
        "Reply persona and tone",
        "Every conversation can use its own persona.",
        "Built-in personas",
        "My personas",
        "This chat only",
        "One-off instruction for this chat…",
        "Apply to this chat",
        "Persona name",
        "Tone and boundaries",
        "Add persona",
        "Edit persona",
        "No custom personas yet. Start from a built-in one, or create your own.",
        "Personas are stored on this phone only and shape drafts; nothing leaves the device.",
        "Persona: %@",
        "%@ copy",
    ]

    /// Translations that are intentionally identical to the English key — the borrowed term
    /// "Persona" (with its format) and the Spanish/French words that happen to match. The
    /// blanket "must differ" check would misreport these as untranslated.
    private static let identityTranslations: Set<String> = [
        "de:Persona: %@",
        "es:General",
        "es:Persona: %@",
        "fr:Agent",
        "fr:Client",
        "it:Persona: %@",
        "nl:Persona: %@",
        "pl:Persona: %@",
        "pt-BR:Persona: %@",
        "tr:Persona: %@",
    ]

    private func lproj(_ code: String) -> Bundle {
        let path = Bundle.main.path(forResource: code, ofType: "lproj")!
        return Bundle(path: path)!
    }

    private func text(_ key: String, in code: String) -> String {
        lproj(code).localizedString(forKey: key, value: nil, table: nil)
    }

    func testEveryKeyResolvesInEveryShippedLanguage() {
        for code in Self.locales {
            for key in Self.keys {
                let value = text(key, in: code)
                XCTAssertFalse(value.isEmpty, "empty \(code) value for \(key)")
                if !Self.identityTranslations.contains("\(code):\(key)") {
                    XCTAssertNotEqual(value, key, "untranslated \(code) key: \(key)")
                }
            }
        }
    }

    func testIdentityTranslationsAreRealTranslations() {
        for entry in Self.identityTranslations {
            let parts = entry.split(separator: ":", maxSplits: 1).map(String.init)
            XCTAssertEqual(parts.count, 2, "malformed identity entry: \(entry)")
            guard parts.count == 2 else { continue }
            XCTAssertEqual(text(parts[1], in: parts[0]), parts[1], "identity no longer holds: \(entry)")
        }
    }

    func testFormatKeysKeepOnePlaceholder() {
        for code in Self.locales {
            for key in ["Persona: %@", "%@ copy"] {
                let value = text(key, in: code)
                XCTAssertEqual(
                    value.components(separatedBy: "%@").count - 1, 1,
                    "\(code) must keep exactly one %@ placeholder: \(value)"
                )
            }
        }
    }

    func testZhHansSpeaksChinese() {
        XCTAssertEqual(text("General", in: "zh-Hans"), "通用")
        XCTAssertEqual(text("Leader", in: "zh-Hans"), "领导")
        XCTAssertEqual(text("Colleague", in: "zh-Hans"), "同事")
        XCTAssertEqual(text("Classmate", in: "zh-Hans"), "同学")
        XCTAssertEqual(text("Friend", in: "zh-Hans"), "朋友")
        XCTAssertEqual(text("Family", in: "zh-Hans"), "家人")
        XCTAssertEqual(text("Boyfriend", in: "zh-Hans"), "男友")
        XCTAssertEqual(text("Girlfriend", in: "zh-Hans"), "女友")
        XCTAssertEqual(text("Client", in: "zh-Hans"), "客户")
        XCTAssertEqual(text("Agent", in: "zh-Hans"), "中介")
        XCTAssertEqual(text("Merchant", in: "zh-Hans"), "商家")
        XCTAssertEqual(text("Reply persona", in: "zh-Hans"), "回复角色")
        XCTAssertEqual(text("Reply persona and tone", in: "zh-Hans"), "回复角色与语气管理")
        XCTAssertEqual(
            String(format: text("Persona: %@", in: "zh-Hans"), text("Leader", in: "zh-Hans")),
            "角色：领导"
        )
        XCTAssertEqual(String(format: text("%@ copy", in: "zh-Hans"), "领导"), "领导 副本")
    }
}
