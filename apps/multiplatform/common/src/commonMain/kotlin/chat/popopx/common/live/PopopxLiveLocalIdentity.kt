package chat.popopx.common.live

import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.settings

/** Stable per-install tag so two devices with the same local DB userId still have distinct live/viewer origins. */
object PopopxLiveLocalIdentity {
  private const val KEY = "popopx.live.device.tag.v1"
  private val cached: String by lazy {
    val existing = runCatching { settings.getStringOrNull(KEY) }.getOrNull()
    if (!existing.isNullOrBlank() && existing.length <= 32) existing
    else {
      val fresh = base64UrlEncode(randomBytes(9))
      runCatching { settings.putString(KEY, fresh) }
      fresh
    }
  }

  fun deviceTag(): String = cached

  fun origin(): String = "device.$cached"

  fun liveId(prefix: String = "user"): String {
    val userId = ChatModel.currentUser.value?.userId ?: 0L
    return "$prefix.$userId.$cached"
  }
}
