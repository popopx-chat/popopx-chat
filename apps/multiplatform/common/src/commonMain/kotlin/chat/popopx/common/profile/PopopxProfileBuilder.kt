package chat.popopx.common.profile

import androidx.compose.runtime.Composable

/**
 * The Me page's "encrypted profile page" builder, ported from `ProfileBuilderView.swift`. It is an expect seam
 * because the editor needs the platform pickers (camera / gallery / documents), which only exist under Android;
 * the desktop actual keeps the pre-port sentence (`me_profile_unavailable`) instead of dead controls.
 */
@Composable
expect fun PopopxProfileBuilderScreen(close: () -> Unit)
