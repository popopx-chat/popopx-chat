package chat.popopx.common.autoreply

import com.russhwolf.settings.PropertiesSettings
import kotlinx.coroutines.runBlocking
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The session-level reply-role layer, pinned at the store and the prompt, not at the UI.
 *
 * Three claims the feature rests on: the eleven presets are complete and pairwise distinct (a
 * duplicated instruction would silently collapse two roles), a binding is per chat and survives a
 * process restart (the store is re-built over the same settings, the way the app cold-starts), and
 * the drafter's prompt carries the bound instruction directly under the role-anchoring line while
 * keeping the owner-turn anchor last. The store tests always use their own [PropertiesSettings] —
 * the global singleton is never written, so the suite stays hermetic.
 */
class PopopxReplyPersonaStoreTest {

  private fun newStore(): PopopxReplyPersonaStore = PopopxReplyPersonaStore(PropertiesSettings(Properties()))

  @Test
  fun theElevenPresetsAreCompleteParsableAndPairwiseDistinct() {
    assertEquals(11, PopopxReplyPreset.entries.size)
    assertEquals(
      listOf(
        "general", "leader", "colleague", "classmate", "friend", "family",
        "boyfriend", "girlfriend", "client", "agent", "merchant",
      ),
      PopopxReplyPreset.entries.map { it.storageValue },
    )
    PopopxReplyPreset.entries.forEach { preset ->
      assertTrue(preset.instruction.isNotBlank(), "${preset.name} carries no instruction")
      assertEquals(preset, PopopxReplyPreset.parse(preset.storageValue))
    }
    // A duplicated instruction under two names would make the choice meaningless.
    assertEquals(11, PopopxReplyPreset.entries.map { it.instruction }.toSet().size)
    assertNull(PopopxReplyPreset.parse(null))
    assertNull(PopopxReplyPreset.parse("boss"))
  }

  @Test
  fun customTemplatesAddUpdateAndPersistAcrossInstances() {
    val settings = PropertiesSettings(Properties())
    val store = PopopxReplyPersonaStore(settings)
    val first = store.addTemplate("好哥们", "语气很熟，可以开玩笑")
    val second = store.addTemplate("二姑", "亲戚口吻，耐心客气")
    assertEquals("r1", first.id)
    assertEquals("r2", second.id)

    store.updateTemplate(first.copy(name = "铁哥们", instruction = "语气随意，可以互损"))
    val reloaded = PopopxReplyPersonaStore(settings)
    assertEquals(listOf("铁哥们", "二姑"), reloaded.loadTemplates().map { it.name })
    // The id is stable across the edit — bindings keep pointing at the right row.
    assertEquals("r1", reloaded.loadTemplates()[0].id)

    // Updating an id that does not exist changes nothing.
    reloaded.updateTemplate(PopopxReplyRoleTemplate("r404", "幽灵", "无"))
    assertEquals(2, reloaded.loadTemplates().size)

    // Values are clamped rather than rejected; a blank name falls back to a fixed label.
    val clamped = reloaded.addTemplate("名".repeat(PopopxReplyPersonaStore.MAX_NAME_CHARS + 10), "规".repeat(PopopxReplyPersonaStore.MAX_INSTRUCTION_CHARS + 10))
    assertEquals(PopopxReplyPersonaStore.MAX_NAME_CHARS, clamped.name.length)
    assertEquals(PopopxReplyPersonaStore.MAX_INSTRUCTION_CHARS, clamped.instruction.length)
    val nameless = reloaded.addTemplate("   ", "只有规则")
    assertTrue(nameless.name.isNotBlank())
  }

  @Test
  fun deletingATemplateSweepsItsBindingsAndNothingElse() {
    val store = newStore()
    val doomed = store.addTemplate("角色A", "规则A")
    val kept = store.addTemplate("角色B", "规则B")
    store.setBinding(1001, PopopxReplyRoleBinding.Template(doomed.id))
    store.setBinding(1002, PopopxReplyRoleBinding.Template(kept.id))
    store.setBinding(1003, PopopxReplyRoleBinding.Preset(PopopxReplyPreset.LEADER))

    store.deleteTemplate(doomed.id)

    assertNull(store.bindingFor(1001))
    assertEquals(PopopxReplyRoleBinding.Template(kept.id), store.bindingFor(1002))
    assertEquals(PopopxReplyRoleBinding.Preset(PopopxReplyPreset.LEADER), store.bindingFor(1003))
    assertEquals(listOf(kept), store.loadTemplates())
    // The swept chat now drafts as the general default, not as a ghost role.
    assertEquals(PopopxReplyPreset.GENERAL.instruction, store.instructionFor(1001))
  }

  @Test
  fun bindingsAreIsolatedPerChatAndSurviveReload() {
    val settings = PropertiesSettings(Properties())
    val store = PopopxReplyPersonaStore(settings)
    val template = store.addTemplate("老同学", "同学口吻，轻松一点")
    val custom = "只回复工作相关，其余一律说稍后联系"
    store.setBinding(7, PopopxReplyRoleBinding.Preset(PopopxReplyPreset.FRIEND))
    store.setBinding(8, PopopxReplyRoleBinding.Template(template.id))
    store.setBinding(9, PopopxReplyRoleBinding.CustomText(custom))
    store.setBinding(10, PopopxReplyRoleBinding.Preset(PopopxReplyPreset.CLIENT))

    // Clearing one chat leaves every other chat untouched.
    store.setBinding(10, null)

    val reloaded = PopopxReplyPersonaStore(settings)
    assertEquals(PopopxReplyRoleBinding.Preset(PopopxReplyPreset.FRIEND), reloaded.bindingFor(7))
    assertEquals(PopopxReplyRoleBinding.Template(template.id), reloaded.bindingFor(8))
    assertEquals(PopopxReplyRoleBinding.CustomText(custom), reloaded.bindingFor(9))
    assertNull(reloaded.bindingFor(10))
    assertNull(reloaded.bindingFor(11))
    assertEquals(setOf(7L, 8L, 9L), reloaded.loadBindings().keys)

    // Resolution per chat: each binding drives its own instruction; unbound chats are general.
    assertEquals(PopopxReplyPreset.FRIEND.instruction, reloaded.instructionFor(7))
    assertEquals("同学口吻，轻松一点", reloaded.instructionFor(8))
    assertEquals(custom, reloaded.instructionFor(9))
    assertEquals(PopopxReplyPreset.GENERAL.instruction, reloaded.instructionFor(11))
  }

  @Test
  fun userTextCannotForgeARecordBoundary() {
    val settings = PropertiesSettings(Properties())
    val store = PopopxReplyPersonaStore(settings)
    val recordSeparator = '\u001E'
    val fieldSeparator = '\u001F'
    val evil = "${recordSeparator}evil${fieldSeparator}r99${fieldSeparator}hijack"
    val template = store.addTemplate("角$evil", "规则$evil")
    store.setBinding(5, PopopxReplyRoleBinding.CustomText("保留$evil"))

    val reloaded = PopopxReplyPersonaStore(settings)
    assertEquals(1, reloaded.loadTemplates().size)
    val reloadedTemplate = assertNotNull(reloaded.loadTemplates().firstOrNull { it.id == template.id })
    assertFalse(reloadedTemplate.name.contains(recordSeparator))
    assertFalse(reloadedTemplate.name.contains(fieldSeparator))
    assertFalse(reloadedTemplate.instruction.contains(recordSeparator))
    val binding = assertNotNull(reloaded.bindingFor(5) as? PopopxReplyRoleBinding.CustomText)
    assertFalse(binding.text.contains(recordSeparator))
    assertFalse(binding.text.contains(fieldSeparator))
  }

  @Test
  fun resolutionFallsBackToTheGeneralPresetWhenTheTargetIsGone() {
    val template = PopopxReplyRoleTemplate("r1", "样式", "样式规则")
    assertEquals(PopopxReplyPreset.GENERAL.instruction, PopopxReplyPersonaStore.resolveInstruction(null, emptyList()))
    assertEquals(
      PopopxReplyPreset.GENERAL.instruction,
      PopopxReplyPersonaStore.resolveInstruction(PopopxReplyRoleBinding.Template("r404"), listOf(template)),
    )
    assertEquals(
      PopopxReplyPreset.GENERAL.instruction,
      PopopxReplyPersonaStore.resolveInstruction(PopopxReplyRoleBinding.CustomText("   "), emptyList()),
    )
    assertEquals(
      "样式规则",
      PopopxReplyPersonaStore.resolveInstruction(PopopxReplyRoleBinding.Template("r1"), listOf(template)),
    )
    assertEquals(
      PopopxReplyPreset.MERCHANT.instruction,
      PopopxReplyPersonaStore.resolveInstruction(PopopxReplyRoleBinding.Preset(PopopxReplyPreset.MERCHANT), emptyList()),
    )
  }
}

/** The prompt seam: the bound role rides under the role-anchoring line, the owner anchor stays last. */
class PopopxReplyPersonaPromptTest {

  @Test
  fun theBoundRoleSitsDirectlyUnderTheRoleAnchoringLine() {
    val peerText = "明天下午的会改到三点，你能来吗"
    val prompt = PopopxAutoReplyPrompt.build(
      text = peerText,
      persona = PopopxAutoReplyPersona.PROFESSIONAL,
      guidelines = emptyList(),
      customPrompt = "",
      roleInstruction = PopopxReplyPreset.LEADER.instruction,
    )
    val lines = prompt.split("\n")
    val anchorIndex = lines.indexOfFirst { it.startsWith("你是机主本人的私密通信助理") }
    val roleIndex = lines.indexOfFirst { it.startsWith("当前会话的回复角色") }
    assertTrue(anchorIndex >= 0, "role-anchoring line missing")
    assertEquals(anchorIndex + 1, roleIndex, "role line must ride directly under the role-anchoring line")
    assertTrue(lines[roleIndex].contains(PopopxReplyPreset.LEADER.instruction))

    // The dialogue frame is unchanged: labeled peer turn, trailing owner anchor, no bare transcript.
    assertTrue(prompt.contains("${PopopxAutoReplyPrompt.PEER_LABEL}：$peerText"))
    assertTrue(prompt.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
    assertFalse("Received message" in prompt)
  }

  @Test
  fun anAbsentOrBlankRoleInstructionAddsNoLine() {
    val absent = PopopxAutoReplyPrompt.build("hi", PopopxAutoReplyPersona.FRIENDLY, emptyList(), "")
    assertFalse("当前会话的回复角色" in absent)
    val blank = PopopxAutoReplyPrompt.build("hi", PopopxAutoReplyPersona.FRIENDLY, emptyList(), "", "   ")
    assertFalse("当前会话的回复角色" in blank)
    assertTrue(blank.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
  }

  @Test
  fun theDrafterSeamResolvesTheChatsRoleIntoThePrompt() = runBlocking<Unit> {
    var captured: String? = null
    val drafter = PopopxAutoReplyDrafter(
      roleInstructionFor = { contactId -> if (contactId == 42L) "对方是长期客户，语气专业克制。" else null },
      generate = { prompt, _ ->
        captured = prompt
        "好的，明天三点见。"
      },
    )
    val input = PopopxAutoReplyIncoming("1:1", 42L, isDirect = true, contactActive = true, text = "明天三点见？")
    val reply = drafter.draft(input, PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.DRAFT))
    assertEquals("好的，明天三点见。", reply)
    val prompt = assertNotNull(captured)
    assertTrue("当前会话的回复角色（语气与边界必须遵守）：对方是长期客户，语气专业克制。" in prompt)
    assertTrue(prompt.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
  }
}
