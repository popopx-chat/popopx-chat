package chat.popopx.common.tips

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The verified manifest, mirrored into Compose state: the tip sheet must recompose when a fresh
 * `manifest.json` lands mid-session, and the engine's plain field cannot trigger that. Same shape and
 * same reason as [chat.popopx.common.channels.PopopxChannelsCatalog].
 */
object PopopxTipsCatalog {
  /** The snapshot (manifest + key-changed stamp); null until a manifest verified. */
  var snapshot by mutableStateOf<PopopxTipsSnapshot?>(null)
    private set

  fun publish(snapshot: PopopxTipsSnapshot?) {
    this.snapshot = snapshot
  }

  val manifest: PopopxCreatorManifest? get() = snapshot?.manifest
}
