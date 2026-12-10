package chat.popopx.common.autoreply

/**
 * The on-device completion socket the platform installs.
 *
 * The engine stack (Ollama probe + JNI MNN) lives in the desktop module, so commonMain can only
 * hold the lambdas — the same seam design as [chat.popopx.common.localai.PopopxLocalAiPortal].
 * Nothing installed, or the lambda answering null, means no model tier spoke and the drafter
 * falls back to its deterministic templates. [activeModelId] names the model [complete] would run
 * on the next turn, so the drafter can pick the compact light-tier template before generating.
 */
object PopopxAutoReplyInference {
  @Volatile
  var complete: ((prompt: String, maxTokens: Int) -> String?)? = null

  @Volatile
  var activeModelId: (() -> String?)? = null
}
