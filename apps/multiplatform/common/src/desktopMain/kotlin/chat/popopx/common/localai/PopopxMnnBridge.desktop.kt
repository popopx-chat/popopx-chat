package chat.popopx.common.localai

/**
 * Desktop lane: the engine page and the routing logic run on the desktop build, but the native
 * MNN runtime does not — a dormant bridge keeps every decision testable while the tier honestly
 * reports DORMANT_BRIDGE (the same shape as the desktop cactus lane).
 */
private object DormantMnnBridge : PopopxMnnNativeBridge {
  override val available: Boolean = false
  override fun load(modelDirectory: String): Boolean = false
  override fun generate(prompt: String, maxTokens: Int): String? = null
  override fun reset() {}
  override fun release() {}
}

actual fun popopxMnnNativeBridge(): PopopxMnnNativeBridge = DormantMnnBridge
