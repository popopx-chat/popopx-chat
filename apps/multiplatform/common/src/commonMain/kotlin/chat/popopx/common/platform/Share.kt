package chat.popopx.common.platform

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.UriHandler
import chat.popopx.common.model.CryptoFile
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

expect fun UriHandler.sendEmail(subject: String, body: CharSequence)

expect fun ClipboardManager.shareText(text: String)
expect fun shareFile(text: String, fileSource: CryptoFile)
expect fun openFile(fileSource: CryptoFile)

/**
 * The sentence every system-share entry puts in front of an invite link. The link is always the sealed
 * `/i/v1/` code, never a bare domain, so the sentence itself can stay server-agnostic.
 */
fun popopxInviteShareText(link: String): String =
  generalGetString(MR.strings.invite_share_sentence).format(link)
