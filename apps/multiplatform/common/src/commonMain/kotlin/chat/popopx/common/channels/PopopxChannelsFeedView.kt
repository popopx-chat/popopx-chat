package chat.popopx.common.channels

import androidx.compose.runtime.Composable

/**
 * The full-screen Channels surface. Android implements the vertical player feed; the desktop app has no
 * ExoPlayer and no shard source, so its actual renders the module's honest "not on this platform" page —
 * the same split the profile builder uses.
 */
@Composable
expect fun PopopxChannelsFeedView(close: () -> Unit)
