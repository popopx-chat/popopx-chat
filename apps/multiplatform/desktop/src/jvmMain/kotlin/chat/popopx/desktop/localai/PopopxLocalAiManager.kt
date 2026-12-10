package chat.popopx.desktop.localai

import chat.popopx.common.autoreply.PopopxAutoReplyInference
import chat.popopx.common.localai.PopopxLocalAiPortal
import chat.popopx.common.localai.PopopxLocalAiTier
import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.platform.preferencesDir
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.desktop.settings.PopopxLocalAiModelsPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** One download's UI state; the settings page renders this directly. */
sealed class PopopxModelUiState {
  data object NotInstalled : PopopxModelUiState()
  data class Downloading(val received: Long, val total: Long) : PopopxModelUiState()
  data object Verifying : PopopxModelUiState()
  data object Installed : PopopxModelUiState()
  data class Failed(val cause: PopopxModelInstallFailure) : PopopxModelUiState()
}

/**
 * The single owner of the built-in models on the Mac: one installer rooted in the user's
 * preferences directory, one router installed into [PopopxLocalAiPortal], and one state map the
 * settings page and the health panel both observe.
 */
object PopopxLocalAiManager {
  val installer: PopopxModelInstaller = PopopxModelInstaller(File(preferencesDir, "local-models"))
  val router: PopopxInferenceRouter = PopopxInferenceRouter(installer)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val cancels = ConcurrentHashMap<String, AtomicBoolean>()

  var states by mutableStateOf<Map<String, PopopxModelUiState>>(
    PopopxLocalModelCatalog.all.associate { model ->
      model.id to if (installer.isInstalled(model)) PopopxModelUiState.Installed else PopopxModelUiState.NotInstalled
    },
  )
    private set

  fun stateOf(model: PopopxLocalModel): PopopxModelUiState =
    states[model.id] ?: PopopxModelUiState.NotInstalled

  fun isBusy(model: PopopxLocalModel): Boolean =
    stateOf(model) is PopopxModelUiState.Downloading || stateOf(model) is PopopxModelUiState.Verifying

  fun install(model: PopopxLocalModel) {
    if (isBusy(model)) return
    val cancel = AtomicBoolean(false)
    cancels[model.id] = cancel
    setState(model, PopopxModelUiState.Downloading(0, model.totalBytes))
    scope.launch {
      try {
        val result = installer.install(
          model = model,
          isCancelled = { cancel.get() },
          onProgress = { received, total -> setState(model, PopopxModelUiState.Downloading(received, total)) },
        )
        when (result) {
          PopopxModelInstallResult.Installed -> setState(model, PopopxModelUiState.Installed)
          PopopxModelInstallResult.Cancelled ->
            setState(model, if (installer.isInstalled(model)) PopopxModelUiState.Installed else PopopxModelUiState.NotInstalled)
          is PopopxModelInstallResult.Failed -> setState(model, PopopxModelUiState.Failed(result.cause))
        }
      } finally {
        cancels.remove(model.id, cancel)
      }
    }
  }

  fun cancel(model: PopopxLocalModel) {
    cancels[model.id]?.set(true)
  }

  fun uninstall(model: PopopxLocalModel) {
    cancels[model.id]?.set(true)
    installer.uninstall(model)
    setState(model, PopopxModelUiState.NotInstalled)
  }

  /** Full digest re-check in the background; the page shows the result. */
  fun verify(model: PopopxLocalModel) {
    if (isBusy(model)) return
    setState(model, PopopxModelUiState.Verifying)
    scope.launch {
      val ok = installer.verify(model)
      setState(
        model,
        if (ok) PopopxModelUiState.Installed
        else PopopxModelUiState.Failed(PopopxModelInstallFailure.Integrity),
      )
    }
  }

  fun status(): PopopxLocalAiStatus = router.status()

  /**
   * The tier that would answer the next request under the current preference and install state.
   * A model installed but never digest-verified still counts: the router verifies on first use, and
   * the card reports which engine *would* serve, not a guarantee the digest holds.
   */
  suspend fun activeTier(): PopopxLocalAiTier = withContext(Dispatchers.IO) {
    val status = router.status()
    val ollamaReady = status.ollama.running && status.ollama.models.isNotEmpty()
    val builtinReady = status.installedModels.isNotEmpty()
    when (PopopxLocalAiSettings.preference) {
      PopopxLocalAiPreference.RULES_ONLY -> PopopxLocalAiTier.Rules
      PopopxLocalAiPreference.BUILTIN_FIRST ->
        if (builtinReady) PopopxLocalAiTier.Builtin
        else if (ollamaReady) PopopxLocalAiTier.Ollama
        else PopopxLocalAiTier.Rules
      PopopxLocalAiPreference.AUTO ->
        if (ollamaReady) PopopxLocalAiTier.Ollama
        else if (builtinReady) PopopxLocalAiTier.Builtin
        else PopopxLocalAiTier.Rules
    }
  }

  private fun setState(model: PopopxLocalModel, state: PopopxModelUiState) {
    states = states + (model.id to state)
  }

  /** Called once from `Main` so commonMain screens reach the router through the portal seam. */
  fun installPortal() {
    PopopxLocalAiPortal.install(router)
    // The engine panel: the Discover card opens this, and the card's status line asks `activeTier`.
    PopopxLocalAiPortal.installPanel(
      opener = {
        ModalManager.start.showModalCloseable(cardScreen = true) { close ->
          PopopxLocalAiModelsPage(close)
        }
      },
      tiers = { activeTier() },
    )
    // The auto-reply drafter's completion tier: the same router the digest and health actions use.
    PopopxAutoReplyInference.complete = { prompt, tokens -> router.complete(prompt, tokens) }
    // Which model that tier would run first — the drafter picks the compact light-tier template on it.
    PopopxAutoReplyInference.activeModelId = { activeBuiltinModelId() }
  }

  /**
   * The built-in model [router] would answer on next, in catalog order (smallest first), or null
   * when no built-in model can serve this turn: rules-only preference, nothing installed, or
   * Ollama is running and takes precedence under [PopopxLocalAiPreference.AUTO].
   */
  fun activeBuiltinModelId(): String? {
    val firstInstalled = PopopxLocalModelCatalog.all.firstOrNull { installer.isInstalled(it) }?.id
    return when (PopopxLocalAiSettings.preference) {
      PopopxLocalAiPreference.RULES_ONLY -> null
      PopopxLocalAiPreference.BUILTIN_FIRST -> firstInstalled
      PopopxLocalAiPreference.AUTO -> {
        val ollama = router.status().ollama
        if (ollama.running && ollama.models.isNotEmpty()) null else firstInstalled
      }
    }
  }
}
