package chat.popopx.common.views.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.channels.PopopxChannelCardContent
import chat.popopx.common.channels.PopopxChannelVideoAccess
import chat.popopx.common.channels.PopopxChannelsCatalog
import chat.popopx.common.channels.PopopxChannelCategory
import chat.popopx.common.channels.popopxChannelCategoryLabel
import chat.popopx.common.channels.popopxDefaultChannelCards
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.util.Locale

@Composable
fun PopopxDiscoverChannelsSection(onOpenChannel: () -> Unit) {
  val localeTag = Locale.getDefault().toLanguageTag()
  var selectedCategoryName by rememberSaveable { mutableStateOf("") }
  val selectedCategory = PopopxChannelCategory.entries.firstOrNull { it.name == selectedCategoryName }
  val cards = remember(localeTag, selectedCategory) {
    popopxDefaultChannelCards(localeTag, selectedCategory)
  }
  Column(
    Modifier.fillMaxWidth().padding(top = PopopxSpace.xxs, bottom = PopopxSpace.xs),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
  ) {
    PopopxCard(
      modifier = Modifier.padding(horizontal = PopopxSpace.gutter),
      contentPadding = PaddingValues(0.dp),
    ) {
      Row(
        Modifier
          .fillMaxWidth()
          .clickable(onClick = onOpenChannel)
          .padding(PopopxSpace.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
      ) {
        Box(
          contentAlignment = Alignment.Center,
          modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(PopopxRadiusControl))
            .background(PopopxBrand.copy(alpha = PopopxAlpha.wash)),
        ) {
          Icon(painterResource(MR.images.ic_videocam_filled), null, Modifier.size(18.dp), tint = PopopxBrand)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            stringResource(MR.strings.cabin_channels_title),
            style = PopopxTypeScale.headline,
            color = MaterialTheme.colors.onBackground,
            maxLines = 1,
          )
          Text(
            stringResource(MR.strings.channels_entry_subtitle),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            maxLines = 2,
          )
        }
      }
    }

    Text(
      stringResource(MR.strings.channels_directory_title),
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier
        .padding(horizontal = PopopxSpace.gutter)
        .padding(top = PopopxSpace.xs),
    )

    Row(
      Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(horizontal = PopopxSpace.gutter),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      PopopxChip(
        text = stringResource(MR.strings.channels_filter_all),
        selected = selectedCategory == null,
        onClick = { selectedCategoryName = "" },
      )
      PopopxChannelCategory.entries.forEach { category ->
        PopopxChip(
          text = popopxChannelCategoryLabel(category, localeTag),
          selected = selectedCategory == category,
          onClick = { selectedCategoryName = category.name },
        )
      }
    }

    val catalogVideos = PopopxChannelsCatalog.videos
    if (catalogVideos.isNotEmpty()) {
      Text(
        stringResource(MR.strings.cabin_channels_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier
          .padding(horizontal = PopopxSpace.gutter)
          .padding(top = PopopxSpace.xs),
      )
      catalogVideos.forEach { video ->
        val paid = PopopxChannelVideoAccess.isPaid(video)
        PopopxCard(
          modifier = Modifier.padding(horizontal = PopopxSpace.gutter),
          contentPadding = PaddingValues(0.dp),
        ) {
          Column(
            Modifier
              .fillMaxWidth()
              .clickable(onClick = onOpenChannel)
              .padding(PopopxSpace.m),
            verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
          ) {
            Text(
              video.title,
              style = PopopxTypeScale.headline,
              color = MaterialTheme.colors.onBackground,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              video.creator + " · " + video.durationSeconds + "s",
              style = PopopxTypeScale.caption,
              fontWeight = FontWeight.SemiBold,
              color = PopopxBrand,
              maxLines = 1,
            )
            Text(
              if (paid) {
                stringResource(MR.strings.popopx_channel_unlock_offer, PopopxChannelVideoAccess.requiredPoints(video))
              } else {
                stringResource(MR.strings.channels_entry_subtitle)
              },
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
    }
    cards.forEach { card ->
      PopopxChannelCard(card, onClick = onOpenChannel)
    }
  }
}

@Composable
private fun PopopxChannelCard(card: PopopxChannelCardContent, onClick: () -> Unit) {
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter),
    contentPadding = PaddingValues(0.dp),
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .clickable(onClick = onClick)
        .padding(PopopxSpace.m),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
    ) {
      Text(
        card.title,
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        card.categoryLabel,
        style = PopopxTypeScale.caption,
        fontWeight = FontWeight.SemiBold,
        color = PopopxBrand,
        maxLines = 1,
      )
      Text(
        card.description,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}
