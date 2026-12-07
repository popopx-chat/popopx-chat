package chat.popopx.common.embedded

import androidx.compose.runtime.Composable

/** The desktop build has no GATT stack; every nearby entry stays hidden. */
@Composable
actual fun rememberPopopxPecsBle(): PopopxPecsBleHost? = null
