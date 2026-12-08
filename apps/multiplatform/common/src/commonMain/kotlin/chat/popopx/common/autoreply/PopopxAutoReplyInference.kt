package chat.popopx.common.autoreply

/**
 * The on-device completion socket the platform installs.
 *
 * The engine stack (Ollama probe + JNI MNN) lives in the desktop module, so commonMain can only
 * hold the lambda — the same seam design as [chat.popopx.common.localai.PopopxLocalAiPortal].
 * Nothing installed, or the lambda answering null, means no model tier spoke and the drafter
 * falls back to its deterministic templates.
 */
object PopopxAutoReplyInference {
  @Volatile
  var complete: ((prompt: String, maxTokens: Int) -> String?)? = null
}
