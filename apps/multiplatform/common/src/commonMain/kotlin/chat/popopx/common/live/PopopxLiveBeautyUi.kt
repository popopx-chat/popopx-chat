package chat.popopx.common.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Slider
import androidx.compose.material.SliderDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlin.math.roundToInt

@Composable
fun LiveBeautyButton(
  settings: PopopxLiveBeautySettings,
  expanded: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  compact: Boolean = false,
) {
  val shape = RoundedCornerShape(if (compact) 12.dp else 14.dp)
  val selected = expanded || settings.isActive
  Row(
    modifier
      .clip(shape)
      .background(if (selected) PopopxBrand else Color.White.copy(alpha = 0.08f), shape)
      .border(1.dp, if (selected) PopopxBrand else Color.White.copy(alpha = 0.18f), shape)
      .clickable(onClick = onClick)
      .padding(horizontal = if (compact) 9.dp else 12.dp, vertical = if (compact) 6.dp else 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(5.dp),
  ) {
    Icon(
      painterResource(MR.images.ic_camera_enhance),
      null,
      Modifier.size(if (compact) 15.dp else 17.dp),
      tint = if (selected) PopopxOnBrand else Color.White.copy(alpha = 0.92f),
    )
    Text(
      stringResource(MR.strings.popopx_live_beauty),
      color = if (selected) PopopxOnBrand else Color.White.copy(alpha = 0.92f),
      fontSize = if (compact) 11.sp else 13.sp,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 1,
    )
  }
}

@Composable
private fun beautyPresetLabel(preset: PopopxLiveBeautyPreset): String = when (preset) {
  PopopxLiveBeautyPreset.OFF -> stringResource(MR.strings.popopx_live_beauty_off)
  PopopxLiveBeautyPreset.NATURAL -> stringResource(MR.strings.popopx_live_beauty_natural)
  PopopxLiveBeautyPreset.REFINED -> stringResource(MR.strings.popopx_live_beauty_refined)
  PopopxLiveBeautyPreset.ROSY -> stringResource(MR.strings.popopx_live_beauty_rosy)
}

@Composable
private fun BeautyPresetChip(label: String, selected: Boolean, onClick: () -> Unit) {
  val shape = RoundedCornerShape(12.dp)
  Box(
    Modifier
      .clip(shape)
      .background(if (selected) PopopxBrand else Color.White.copy(alpha = 0.1f), shape)
      .border(1.dp, if (selected) PopopxBrand else Color.White.copy(alpha = 0.2f), shape)
      .clickable(onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 6.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = label,
      color = if (selected) PopopxOnBrand else Color.White.copy(alpha = 0.9f),
      fontSize = 11.sp,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 1,
    )
  }
}

@Composable
private fun BeautySlider(
  label: String,
  value: Float,
  compact: Boolean,
  onValueChange: (Float) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
      Text(
        text = label,
        color = Color.White.copy(alpha = 0.9f),
        fontSize = if (compact) 11.sp else 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.weight(1f),
      )
      Text(
        text = "${(PopopxLiveBeautySettings.clamp01(value) * 100f).roundToInt()}%",
        color = Color.White.copy(alpha = 0.78f),
        fontSize = 11.sp,
      )
    }
    Slider(
      value = PopopxLiveBeautySettings.clamp01(value),
      onValueChange = { onValueChange(PopopxLiveBeautySettings.clamp01(it)) },
      valueRange = 0f..1f,
      colors = SliderDefaults.colors(
        thumbColor = PopopxBrand,
        activeTrackColor = PopopxBrand,
        inactiveTrackColor = Color.White.copy(alpha = 0.24f),
      ),
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
fun LiveBeautyPanel(
  settings: PopopxLiveBeautySettings,
  preset: PopopxLiveBeautyPreset?,
  onChange: (PopopxLiveBeautySettings, PopopxLiveBeautyPreset?) -> Unit,
  modifier: Modifier = Modifier,
  compact: Boolean = false,
  onClose: (() -> Unit)? = null,
) {
  LiquidGlassSurface(
    modifier = modifier.fillMaxWidth(),
    cornerRadius = if (compact) 16.dp else 20.dp,
    darkOverride = true,
    contentPadding = PaddingValues(horizontal = 12.dp, vertical = if (compact) 8.dp else 12.dp),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Icon(painterResource(MR.images.ic_camera_enhance), null, Modifier.size(18.dp), tint = Color.White)
        Text(
          stringResource(MR.strings.popopx_live_beauty_title),
          color = Color.White,
          style = PopopxTypeScale.headline,
        )
        Spacer(Modifier.weight(1f))
        if (settings.isActive) {
          val average = ((settings.smooth + settings.whiten + settings.rosy) * 100f / 3f).roundToInt()
          Text("$average%", color = PopopxBrand, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        } else {
          Text(
            stringResource(MR.strings.popopx_live_beauty_off),
            color = Color.White.copy(alpha = 0.55f),
            fontSize = 11.sp,
          )
        }
        if (onClose != null) {
          Icon(
            painterResource(MR.images.ic_close),
            null,
            Modifier
              .size(22.dp)
              .clip(RoundedCornerShape(11.dp))
              .clickable(onClick = onClose)
              .padding(3.dp),
            tint = Color.White.copy(alpha = 0.8f),
          )
        }
      }
      Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        PopopxLiveBeautyPreset.entries.forEach { option ->
          BeautyPresetChip(
            label = beautyPresetLabel(option),
            selected = preset == option,
            onClick = { onChange(option.settings, option) },
          )
        }
      }
      BeautySlider(
        label = stringResource(MR.strings.popopx_live_beauty_smooth),
        value = settings.smooth,
        compact = compact,
      ) { value ->
        val next = settings.with(smooth = value)
        onChange(next, PopopxLiveBeautyPreset.forSettings(next))
      }
      BeautySlider(
        label = stringResource(MR.strings.popopx_live_beauty_whiten),
        value = settings.whiten,
        compact = compact,
      ) { value ->
        val next = settings.with(whiten = value)
        onChange(next, PopopxLiveBeautyPreset.forSettings(next))
      }
      BeautySlider(
        label = stringResource(MR.strings.popopx_live_beauty_rosy_level),
        value = settings.rosy,
        compact = compact,
      ) { value ->
        val next = settings.with(rosy = value)
        onChange(next, PopopxLiveBeautyPreset.forSettings(next))
      }
    }
  }
}
