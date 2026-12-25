package chat.popopx.common.views.eco

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.discover.PopopxNodeResultCard
import chat.popopx.common.discover.PopopxNodeResultStatus
import chat.popopx.common.discover.localizedTitle
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxWarningInk
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.ui.theme.sectionCardColor
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource

// The phone's half of the Mac Node's result receipt, ported from
// apps/ios/Shared/Features/ChatRoom/PopopxMessageBubble.swift (`PopopxNodeResultCardBubble`).
//
// Information, not control: the row is the node's answer to a command that already left this device, so the
// card carries no buttons — the next move is a new request from Discover or the assistant, and a control here
// would be a second, unconfirmed path to the same command. The line itself has no marker at all (the host
// emits `✅ <engine> · <headline> · <ms>` as plain text), which is why the mount beside this file gates on the
// bonded contact rather than on the text: the same words from anybody else keep their ordinary bubble.
//
// The seal/triangle glyph is the whole status vocabulary. Everything drawn here is a fact the node stated —
// engine name, headline, detail, duration — so the card invents no label of its own, and the duration reuses
// the existing "%d ms" resource rather than minting a second format string.
@Composable
fun PopopxNodeResultCardView(card: PopopxNodeResultCard) {
  val succeeded = card.status == PopopxNodeResultStatus.SUCCEEDED
  val statusInk = if (succeeded) PopopxSuccessInk else PopopxWarningInk
  Surface(
    Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(PopopxRadiusCard),
    color = sectionCardColor(),
    elevation = if (isInDarkTheme()) 0.dp else 1.dp,
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(
          painterResource(if (succeeded) MR.images.ic_check_circle_filled else MR.images.ic_warning),
          null,
          Modifier.size(14.dp),
          tint = statusInk
        )
        Text(card.serviceId.localizedTitle(), fontSize = 13.sp, color = MaterialTheme.colors.secondary)
        card.durationMilliseconds?.let {
          Text(
            String.format(generalGetString(MR.strings.relay_latency_ms), it),
            fontSize = 12.sp,
            color = MaterialTheme.colors.secondary
          )
        }
      }
      Text(
        card.headline,
        fontSize = 17.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onBackground
      )
      if (card.detail.isNotEmpty()) {
        Text(
          card.detail,
          fontSize = 14.sp,
          color = MaterialTheme.colors.secondary,
          maxLines = 4,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
  }
}
