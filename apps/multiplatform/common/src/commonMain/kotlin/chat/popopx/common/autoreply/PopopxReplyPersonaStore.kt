package chat.popopx.common.autoreply

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.localized
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * The eleven built-in relationship presets for reply drafting, safest neutral first.
 *
 * [instruction] is what the prompt carries — a tone and a boundary for the model, written for the
 * model rather than for the settings screen (the screen shows the localized [storageValue]-mapped
 * name via `popopxReplyPresetLabel`). Every preset's boundary line exists because the neutral
 * safety rules alone still let a role over-commit: a 领导 reply cannot promise results, a 客户 reply
 * cannot name a price, a 商家 thread never needs a verification code.
 */
enum class PopopxReplyPreset(val storageValue: String, val instruction: String) {
  GENERAL("general", "对方是普通关系。语气自然、礼貌、直接回应消息本身；不刻意热络也不冷淡，不主动打探任何私人信息。"),
  LEADER("leader", "对方是领导。语气恭敬、简洁，先回应要点；不开玩笑、不闲聊，不承诺任何时间、资源或结果。"),
  COLLEAGUE("colleague", "对方是同事。语气平实、就事论事的协作口吻；不轻易承诺工作安排与期限，需要时先确认细节。"),
  CLASSMATE("classmate", "对方是同学。语气轻松随和，可以口语化、带一点熟络感；不打听也不透露任何第三方的隐私。"),
  FRIEND("friend", "对方是朋友。语气温暖随意、有来有回；涉及借钱、密码、验证码一律不给，也不主动问。"),
  FAMILY("family", "对方是家人。语气亲近、耐心、报平安式回应；不顶撞不争辩，不替家人做决定，涉及用钱的事先缓一缓。"),
  BOYFRIEND("boyfriend", "对方是女朋友。以男朋友的身份回复：温柔体贴、简短关心；不油腔滑调，不承诺礼物、红包或任何花费。"),
  GIRLFRIEND("girlfriend", "对方是男朋友。以女朋友的身份回复：亲昵自然、可以带点撒娇，留一点互动余地；不查岗、不追问行踪。"),
  CLIENT("client", "对方是客户。语气礼貌专业：确认需求、给出下一步；绝不承诺价格、折扣、交付时间或任何结果。"),
  AGENT("agent", "对方是中介。语气务实直接：围绕对方提供的机会确认关键信息与条件；不轻信，也不失礼。"),
  MERCHANT("merchant", "对方是商家。语气简明务实：围绕订单、商品或服务确认信息；绝不提供验证码、密码或支付凭证。"),
  ;

  companion object {
    fun parse(value: String?): PopopxReplyPreset? = entries.firstOrNull { it.storageValue == value }
  }
}

/** One user-authored role template: a display name and the tone/boundary instruction it injects. */
data class PopopxReplyRoleTemplate(
  val id: String,
  val name: String,
  val instruction: String,
)

/** What a chat is bound to; absent binding means the [PopopxReplyPreset.GENERAL] default. */
sealed interface PopopxReplyRoleBinding {
  data class Preset(val preset: PopopxReplyPreset) : PopopxReplyRoleBinding
  data class Template(val templateId: String) : PopopxReplyRoleBinding
  /** Requirements typed for this one contact on the spot — no template, no name. */
  data class CustomText(val text: String) : PopopxReplyRoleBinding
}

/**
 * Local persistence for reply-role templates and per-chat bindings — everything stays on this
 * device; nothing in this file has a network path.
 *
 * Serialization is deliberately dumb (record/field separators, one preferences key per concern):
 * templates live in one list key, and each chat's binding is one key of its own so a cleared
 * binding leaves no key behind — the same shape [PopopxAutoReplyStore] uses for its overrides.
 * Values are clamped and separator-stripped on write: user text must never be able to forge a
 * record boundary.
 */
class PopopxReplyPersonaStore(private val defaults: Settings) {

  fun loadTemplates(): List<PopopxReplyRoleTemplate> = decodeTemplates(defaults.getStringOrNull(KEY_TEMPLATES))

  fun addTemplate(name: String, instruction: String): PopopxReplyRoleTemplate {
    val cleanName = sanitize(name).take(MAX_NAME_CHARS).ifBlank { DEFAULT_TEMPLATE_NAME }
    val cleanInstruction = sanitize(instruction).take(MAX_INSTRUCTION_CHARS)
    val template = PopopxReplyRoleTemplate(nextTemplateId(), cleanName, cleanInstruction)
    saveTemplates(loadTemplates() + template)
    return template
  }

  fun updateTemplate(template: PopopxReplyRoleTemplate) {
    val existing = loadTemplates()
    if (existing.none { it.id == template.id }) return
    val clean = template.copy(
      name = sanitize(template.name).take(MAX_NAME_CHARS).ifBlank { DEFAULT_TEMPLATE_NAME },
      instruction = sanitize(template.instruction).take(MAX_INSTRUCTION_CHARS),
    )
    saveTemplates(existing.map { if (it.id == clean.id) clean else it })
  }

  /** Removes the template and every chat binding that pointed at it — a dangling id would silently
   *  keep resolving to the default with the capsule still naming a role that no longer exists. */
  fun deleteTemplate(id: String) {
    saveTemplates(loadTemplates().filterNot { it.id == id })
    for (key in defaults.keys.toList()) {
      if (!key.startsWith(CHAT_PREFIX)) continue
      val binding = decodeBinding(defaults.getStringOrNull(key))
      if (binding is PopopxReplyRoleBinding.Template && binding.templateId == id) defaults.remove(key)
    }
  }

  fun bindingFor(contactId: Long): PopopxReplyRoleBinding? = decodeBinding(defaults.getStringOrNull(CHAT_PREFIX + contactId))

  fun setBinding(contactId: Long, binding: PopopxReplyRoleBinding?) {
    val key = CHAT_PREFIX + contactId
    if (binding == null) {
      defaults.remove(key)
      return
    }
    defaults.putString(key, encodeBinding(binding))
  }

  fun loadBindings(): Map<Long, PopopxReplyRoleBinding> {
    val result = HashMap<Long, PopopxReplyRoleBinding>()
    for (key in defaults.keys) {
      if (!key.startsWith(CHAT_PREFIX)) continue
      val contactId = key.removePrefix(CHAT_PREFIX).toLongOrNull() ?: continue
      decodeBinding(defaults.getStringOrNull(key))?.let { result[contactId] = it }
    }
    return result
  }

  /** The instruction the prompt must carry for this chat; unbound and unresolvable chats fall back
   *  to the general preset so the prompt always states a role. */
  fun instructionFor(contactId: Long): String = resolveInstruction(bindingFor(contactId), loadTemplates())

  private fun nextTemplateId(): String {
    val used = loadTemplates().mapNotNull { it.id.removePrefix(ID_PREFIX).toIntOrNull() }.maxOrNull() ?: 0
    return ID_PREFIX + (used + 1)
  }

  private fun saveTemplates(templates: List<PopopxReplyRoleTemplate>) {
    if (templates.isEmpty()) {
      defaults.remove(KEY_TEMPLATES)
      return
    }
    defaults.putString(
      KEY_TEMPLATES,
      templates.joinToString(RECORD_SEPARATOR.toString()) { t ->
        listOf(t.id, sanitize(t.name).take(MAX_NAME_CHARS), sanitize(t.instruction).take(MAX_INSTRUCTION_CHARS))
          .joinToString(FIELD_SEPARATOR.toString())
      },
    )
  }

  private fun decodeTemplates(raw: String?): List<PopopxReplyRoleTemplate> {
    if (raw.isNullOrEmpty()) return emptyList()
    val seen = HashSet<String>()
    return raw.split(RECORD_SEPARATOR).mapNotNull { record ->
      val fields = record.split(FIELD_SEPARATOR)
      if (fields.size < 3) return@mapNotNull null
      val id = fields[0].trim()
      if (id.isEmpty() || !seen.add(id)) return@mapNotNull null
      val name = fields[1].trim().ifBlank { DEFAULT_TEMPLATE_NAME }
      val instruction = fields[2]
      PopopxReplyRoleTemplate(id, name, instruction)
    }
  }

  private fun encodeBinding(binding: PopopxReplyRoleBinding): String = when (binding) {
    is PopopxReplyRoleBinding.Preset -> BINDING_PRESET + binding.preset.storageValue
    is PopopxReplyRoleBinding.Template -> BINDING_TEMPLATE + binding.templateId
    is PopopxReplyRoleBinding.CustomText -> BINDING_TEXT + sanitize(binding.text).take(MAX_INSTRUCTION_CHARS)
  }

  private fun decodeBinding(raw: String?): PopopxReplyRoleBinding? {
    val value = raw ?: return null
    return when {
      value.startsWith(BINDING_PRESET) -> PopopxReplyPreset.parse(value.removePrefix(BINDING_PRESET))
        ?.let { PopopxReplyRoleBinding.Preset(it) }
      value.startsWith(BINDING_TEMPLATE) -> value.removePrefix(BINDING_TEMPLATE).trim()
        .takeIf { it.isNotEmpty() }
        ?.let { PopopxReplyRoleBinding.Template(it) }
      value.startsWith(BINDING_TEXT) -> value.removePrefix(BINDING_TEXT)
        .takeIf { it.isNotBlank() }
        ?.let { PopopxReplyRoleBinding.CustomText(it) }
      else -> null
    }
  }

  companion object {
    const val MAX_NAME_CHARS = 40
    const val MAX_INSTRUCTION_CHARS = 400
    private const val DEFAULT_TEMPLATE_NAME = "自定义角色"
    private const val ID_PREFIX = "r"
    private const val KEY_TEMPLATES = "popopx.autoreply.role.templates"
    private const val CHAT_PREFIX = "popopx.autoreply.role.chat."
    private const val BINDING_PRESET = "p:"
    private const val BINDING_TEMPLATE = "t:"
    private const val BINDING_TEXT = "x:"
    private val RECORD_SEPARATOR = '\u001E'
    private val FIELD_SEPARATOR = '\u001F'

    private fun sanitize(text: String): String =
      text.replace(RECORD_SEPARATOR, ' ').replace(FIELD_SEPARATOR, ' ').trim()

    /** Pure resolution so the drafter, the capsule and the tests agree on one rule. */
    fun resolveInstruction(binding: PopopxReplyRoleBinding?, templates: List<PopopxReplyRoleTemplate>): String =
      when (binding) {
        is PopopxReplyRoleBinding.Preset -> binding.preset.instruction
        is PopopxReplyRoleBinding.Template ->
          templates.firstOrNull { it.id == binding.templateId }?.instruction?.takeIf { it.isNotBlank() }
            ?: PopopxReplyPreset.GENERAL.instruction
        is PopopxReplyRoleBinding.CustomText -> binding.text.takeIf { it.isNotBlank() }
          ?: PopopxReplyPreset.GENERAL.instruction
        null -> PopopxReplyPreset.GENERAL.instruction
      }

    /** The short role NAME the compact light-tier template addresses ("正在用「<角色名>」的口吻"):
     *  presets resolve through the injected localized label, templates carry their user-given
     *  name, and on-the-spot requirements (or no binding) fall back to the general label. */
    fun resolveRoleName(
      binding: PopopxReplyRoleBinding?,
      templates: List<PopopxReplyRoleTemplate>,
      presetLabel: (PopopxReplyPreset) -> String,
    ): String = when (binding) {
      is PopopxReplyRoleBinding.Preset -> presetLabel(binding.preset)
      is PopopxReplyRoleBinding.Template ->
        templates.firstOrNull { it.id == binding.templateId }?.name?.takeIf { it.isNotBlank() }
          ?: presetLabel(PopopxReplyPreset.GENERAL)
      is PopopxReplyRoleBinding.CustomText -> presetLabel(PopopxReplyPreset.GENERAL)
      null -> presetLabel(PopopxReplyPreset.GENERAL)
    }
  }
}

/**
 * The live singleton the UI observes and the drafter reads.
 *
 * [templates] and [bindings] are Compose-observable snapshots; every mutation persists first and
 * publishes after, so a crash cannot leave the UI naming a role the disk never took — the same
 * persist-then-publish order [PopopxAutoReplySettings] uses.
 */
object PopopxReplyPersonaSettings {
  val store = PopopxReplyPersonaStore(settings)

  var templates by mutableStateOf(store.loadTemplates())
    private set

  var bindings by mutableStateOf(store.loadBindings())
    private set

  fun bindingFor(contactId: Long): PopopxReplyRoleBinding? = bindings[contactId]

  fun instructionFor(contactId: Long): String = PopopxReplyPersonaStore.resolveInstruction(bindingFor(contactId), templates)

  /** The role NAME the compact light-tier template addresses, localized for presets. */
  fun roleNameFor(contactId: Long): String =
    PopopxReplyPersonaStore.resolveRoleName(bindingFor(contactId), templates) { preset ->
      popopxReplyPresetLabel(preset).localized()
    }

  fun setBinding(contactId: Long, binding: PopopxReplyRoleBinding?) {
    store.setBinding(contactId, binding)
    bindings = store.loadBindings()
  }

  fun addTemplate(name: String, instruction: String): PopopxReplyRoleTemplate {
    val template = store.addTemplate(name, instruction)
    templates = store.loadTemplates()
    return template
  }

  fun updateTemplate(template: PopopxReplyRoleTemplate) {
    store.updateTemplate(template)
    templates = store.loadTemplates()
  }

  fun deleteTemplate(id: String) {
    store.deleteTemplate(id)
    templates = store.loadTemplates()
    bindings = store.loadBindings()
  }
}
