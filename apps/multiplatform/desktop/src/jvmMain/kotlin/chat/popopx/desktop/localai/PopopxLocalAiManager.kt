package chat.popopx.desktop.localai

import chat.popopx.common.localai.PopopxLocalAiPortal
import chat.popopx.common.localai.PopopxLocalModel
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.platform.preferencesDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
  data class Failed(val reason: String) : PopopxModelUiState()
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
        val ok = installer.install(
          model = model,
          isCancelled = { cancel.get() },
          onProgress = { received, total -> setState(model, PopopxModelUiState.Downloading(received, total)) },
        )
        when {
          cancel.get() -> setState(model, if (installer.isInstalled(model)) PopopxModelUiState.Installed else PopopxModelUiState.NotInstalled)
          ok -> setState(model, PopopxModelUiState.Installed)
          else -> setState(model, PopopxModelUiState.Failed("download or digest failed"))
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
      setState(model, if (ok) PopopxModelUiState.Installed else PopopxModelUiState.Failed("digest mismatch"))
    }
  }

  fun status(): PopopxLocalAiStatus = router.status()

  private fun setState(model: PopopxLocalModel, state: PopopxModelUiState) {
    states = states + (model.id to state)
  }

  /** Called once from `Main` so commonMain screens reach the router through the portal seam. */
  fun installPortal() {
    PopopxLocalAiPortal.install(router)
  }
}
