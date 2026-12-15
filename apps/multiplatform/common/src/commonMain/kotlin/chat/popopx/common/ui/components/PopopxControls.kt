package chat.popopx.common.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Switch
import androidx.compose.material.SwitchDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnDanger
import chat.popopx.common.ui.theme.PopopxPressScale
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSnappySpring
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.popopxFiniteSpec
import chat.popopx.common.ui.theme.popopxReducedMotion
import chat.popopx.common.views.helpers.AutoMirroredIcon
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource

/**
 * The press contract of the Android design system: scale 0.97 on the snappy spring, ripple intact,
 * bounds unchanged. `haptic` is reserved for commits (primary action), not for navigation.
 */
@Composable
fun PopopxPressable(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  onClickLabel: String? = null,
  haptic: Boolean = false,
  content: @Composable BoxScope.() -> Unit,
) {
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()
  val haptics = LocalHapticFeedback.current
  val reduced = popopxReducedMotion()
  val scale by animateFloatAsState(
    targetValue = if (pressed && !reduced) PopopxPressScale else 1f,
    animationSpec = popopxFiniteSpec(reduced, PopopxSnappySpring),
    label = "popopx-press"
  )
  // The commit haptic belongs to the moment the finger lands, not to the release: a tap
  // that is dragged away must still have acknowledged the press the user actually made.
  LaunchedEffect(pressed) {
    if (pressed && enabled && haptic) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
  }
  Box(
    modifier
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
        alpha = if (pressed && reduced) 0.86f else 1f
      }
      .clickable(
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        enabled = enabled,
        onClickLabel = onClickLabel,
        onClick = onClick
      ),
    content = content
  )
}

@Composable
fun PopopxPrimaryButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageResource? = null,
  enabled: Boolean = true,
  loading: Boolean = false,
  mirrorIcon: Boolean = false,
  loadingText: String? = null,
) {
  PopopxPressable(
    onClick = onClick,
    enabled = enabled && !loading,
    modifier = modifier.fillMaxWidth(),
    haptic = true,
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.button),
      shape = RoundedCornerShape(PopopxRadiusControl),
      color = PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled),
    ) {
      Box(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
        contentAlignment = Alignment.Center
      ) {
        if (loading) {
          Row(
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
            verticalAlignment = Alignment.CenterVertically
          ) {
            CircularProgressIndicator(Modifier.size(16.dp), color = PopopxOnBrand, strokeWidth = 2.dp)
            if (loadingText != null) {
              Text(loadingText, style = PopopxTypeScale.headline, color = PopopxOnBrand, maxLines = 1)
            }
          }
        } else {
          Row(
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
            verticalAlignment = Alignment.CenterVertically
          ) {
            if (icon != null) {
              if (mirrorIcon) {
                AutoMirroredIcon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxOnBrand)
              } else {
                Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxOnBrand)
              }
            }
            Text(text, style = PopopxTypeScale.headline, color = PopopxOnBrand, maxLines = 1)
          }
        }
      }
    }
  }
}

@Composable
fun PopopxSecondaryButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageResource? = null,
  enabled: Boolean = true,
  mirrorIcon: Boolean = false,
  loading: Boolean = false,
  loadingText: String? = null,
) {
  PopopxPressable(
    onClick = onClick,
    enabled = enabled && !loading,
    modifier = modifier.fillMaxWidth(),
    haptic = true,
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.button),
      shape = RoundedCornerShape(PopopxRadiusControl),
      color = PopopxSurface,
      border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
    ) {
      Box(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
        contentAlignment = Alignment.Center
      ) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
          verticalAlignment = Alignment.CenterVertically
        ) {
          if (loading) {
            CircularProgressIndicator(Modifier.size(16.dp), color = PopopxBrand, strokeWidth = 2.dp)
            if (loadingText != null) {
              Text(loadingText, style = PopopxTypeScale.headline, color = PopopxBrand, maxLines = 1)
            }
          } else {
            if (icon != null) {
              val tint = PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled)
              if (mirrorIcon) {
                AutoMirroredIcon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = tint)
              } else {
                Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = tint)
              }
            }
            Text(
              text,
              style = PopopxTypeScale.headline,
              color = PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled),
              maxLines = 1
            )
          }
        }
      }
    }
  }
}

@Composable
fun PopopxGhostButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageResource? = null,
  mirrorIcon: Boolean = false,
) {
  PopopxPressable(onClick = onClick, modifier = modifier.fillMaxWidth()) {
    Row(
      Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.hitTarget)
        .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.s),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs, Alignment.CenterHorizontally),
      verticalAlignment = Alignment.CenterVertically
    ) {
      if (icon != null) {
        if (mirrorIcon) {
          AutoMirroredIcon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
        } else {
          Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
        }
      }
      Text(text, style = PopopxTypeScale.headline, color = PopopxBrand, maxLines = 1)
    }
  }
}

/** The paired action of a QR pass card: one primary, one outlined, both 48dp. */
@Composable
fun PopopxActionButton(
  text: String,
  icon: ImageResource,
  primary: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  loading: Boolean = false,
  loadingText: String? = null,
) {
  PopopxActionButton(text, painterResource(icon), primary, onClick, modifier, enabled, loading, loadingText)
}

@Composable
fun PopopxActionButton(
  text: String,
  icon: androidx.compose.ui.graphics.painter.Painter,
  primary: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  loading: Boolean = false,
  loadingText: String? = null,
) {
  PopopxPressable(
    onClick = onClick,
    enabled = enabled && !loading,
    modifier = modifier,
    haptic = true,
  ) {
    Surface(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.hitTarget),
      shape = RoundedCornerShape(PopopxRadiusControl),
      color = if (primary) PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled) else PopopxSurface,
      border = if (primary) null else BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
    ) {
      Row(
        Modifier
          .fillMaxWidth()
          .heightIn(min = PopopxSize.hitTarget)
          .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.s),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
      ) {
        val ink = if (primary) PopopxOnBrand else PopopxBrand.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled)
        if (loading) {
          CircularProgressIndicator(Modifier.size(16.dp), color = ink, strokeWidth = 2.dp)
          if (loadingText != null) {
            Text(loadingText, style = PopopxTypeScale.calloutSmall.copy(fontWeight = FontWeight.SemiBold), color = ink, maxLines = 1)
          }
        } else {
          Icon(icon, null, Modifier.size(PopopxSize.iconM), tint = ink)
          Text(text, style = PopopxTypeScale.calloutSmall.copy(fontWeight = FontWeight.SemiBold), color = ink, maxLines = 1)
        }
      }
    }
  }
}

/**
 * A filter chip: a 32dp visual inside a 48dp hit target, brand-filled when selected. The visual is
 * the state; the semantics expose selected so TalkBack does not have to infer it from colour.
 */
@Composable
fun PopopxChip(
  text: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageResource? = null,
) {
  val interactionSource = remember { MutableInteractionSource() }
  val shape = RoundedCornerShape(PopopxRadiusChip)
  Box(
    modifier
      .heightIn(min = PopopxSize.hitTarget)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .selectable(
        selected = selected,
        interactionSource = interactionSource,
        indication = LocalIndication.current,
        role = Role.Button,
        onClick = onClick
      ),
    contentAlignment = Alignment.Center
  ) {
    Row(
      Modifier
        .heightIn(min = PopopxSize.pill)
        .clip(shape)
        .background(if (selected) PopopxBrand else PopopxSurface, shape)
        .border(PopopxSize.hairline, if (selected) Color.Transparent else PopopxHairlineStrong, shape)
        .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xxs),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
      verticalAlignment = Alignment.CenterVertically
    ) {
      if (icon != null) {
        Icon(
          painterResource(icon),
          null,
          Modifier.size(PopopxSize.iconS),
          tint = if (selected) PopopxOnBrand else PopopxBrand
        )
      }
      Text(
        text,
        style = PopopxTypeScale.subheadline,
        color = if (selected) PopopxOnBrand else MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

/**
 * The dot-tier status pill: a 32dp circle with an 8dp breathing dot, or a 48dp capsule once the
 * screen has room for the label. The whole pill is one accessibility node.
 */
@Composable
fun PopopxStatusPill(
  icon: ImageResource,
  tint: Color,
  text: String?,
  spoken: String,
  modifier: Modifier = Modifier,
  breathing: Boolean = false,
) {
  val reduced = popopxReducedMotion()
  val dim by if (breathing && !reduced) {
    val transition = rememberInfiniteTransition(label = "popopx-status-breath")
    transition.animateFloat(
      initialValue = 1f,
      targetValue = 0.45f,
      animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Reverse),
      label = "popopx-status-dim"
    )
  } else {
    remember { mutableStateOf(1f) }
  }
  val shape = if (text == null) CircleShape else RoundedCornerShape(PopopxSpace.l)
  Row(
    modifier = modifier
      .then(if (text == null) Modifier.size(PopopxSize.pill) else Modifier.heightIn(min = PopopxSize.hitTarget))
      .clip(shape)
      .background(PopopxSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .then(if (text == null) Modifier else Modifier.padding(horizontal = PopopxSpace.m))
      .clearAndSetSemantics { contentDescription = spoken },
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Box(
      Modifier
        .size(PopopxSize.statusDot)
        .graphicsLayer {
          alpha = dim
          scaleX = 0.8f + 0.2f * dim
          scaleY = 0.8f + 0.2f * dim
        }
        .background(tint, CircleShape)
    )
    Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = tint)
    if (text != null) {
      Text(text, style = PopopxTypeScale.subheadline, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
    }
  }
}

@Composable
fun PopopxBadge(text: String, modifier: Modifier = Modifier) {
  Text(
    text,
    style = PopopxTypeScale.metricSmall,
    color = PopopxOnDanger,
    maxLines = 1,
    modifier = modifier
      .background(PopopxDangerFill, CircleShape)
      .padding(horizontal = PopopxSpace.xxs, vertical = 1.dp)
  )
}

@Composable
fun PopopxSwitch(
  checked: Boolean,
  onCheckedChange: ((Boolean) -> Unit)?,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  val haptics = LocalHapticFeedback.current
  Switch(
    checked = checked,
    onCheckedChange = if (onCheckedChange == null) null else { next ->
      haptics.performHapticFeedback(if (next) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
      onCheckedChange(next)
    },
    modifier = modifier,
    enabled = enabled,
    colors = SwitchDefaults.colors(
      checkedThumbColor = PopopxOnBrand,
      checkedTrackColor = PopopxBrand,
      uncheckedThumbColor = Color.White,
      uncheckedTrackColor = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.track),
    )
  )
}

/** Icon badge, label, trailing value and a chevron that mirrors under RTL. */
@Composable
fun PopopxPickerRow(
  label: String,
  value: String?,
  icon: ImageResource,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  tint: Color = PopopxBrand,
  stacked: Boolean = false,
  solidIcon: Boolean = false,
  note: String? = null,
) {
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    PopopxIconBadge(icon, if (enabled) tint else PopopxLabelHint, solid = solidIcon)
    Spacer(Modifier.width(PopopxSpace.s))
    if (stacked) {
      // iOS `stacked`: the title keeps the whole first line and the value sits under it, left-aligned;
      // side by side a long title plus a long balance split the title into one word per line.
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          label,
          style = PopopxTypeScale.body,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary)
        )
        if (value != null) {
          Text(
            value,
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
    } else {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          label,
          style = PopopxTypeScale.body,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary),
        )
        if (note != null) {
          Text(
            note,
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
      }
      Spacer(Modifier.width(PopopxSpace.xs))
      if (value != null) {
        // Both cells weight-split the row and the value wraps to two lines, matching the iOS row
        // (`lineLimit(2)` + layout priority). With the value unweighted it measured first at its full
        // one-line width and pushed the label into a 5-line ribbon ("Erase offline mesh data now").
        Text(
          value,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          textAlign = TextAlign.End,
          modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(6.dp))
      }
    }
    AutoMirroredIcon(
      painterResource(MR.images.ic_chevron_right),
      null,
      Modifier.size(PopopxSize.iconL),
      tint = PopopxLabelHint
    )
  }
}

/** A labelled switch row. The row is the 48dp target; the switch itself is drawn, not a second target. */
@Composable
fun PopopxToggleRow(
  title: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  note: String? = null,
  icon: ImageResource? = null,
  tint: Color = PopopxBrand,
  enabled: Boolean = true,
  solidIcon: Boolean = false,
) {
  val haptics = LocalHapticFeedback.current
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .toggleable(
        value = checked,
        enabled = enabled,
        role = Role.Switch,
        onValueChange = {
          haptics.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
          onCheckedChange(it)
        }
      )
      .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    if (icon != null) {
      PopopxIconBadge(icon, if (enabled) tint else PopopxLabelHint, solid = solidIcon)
      Spacer(Modifier.width(PopopxSpace.s))
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        title,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface.copy(alpha = if (enabled) 1f else PopopxAlpha.secondary)
      )
      if (note != null) {
        Text(
          note,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
        )
      }
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    PopopxSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
  }
}

/**
 * Six independent boxes over one transparent native field: paste, backspace, one-time-code
 * autofill and the screen reader still see a single text field; the eye sees a six-cell code.
 */
@Composable
fun PopopxOtpCodeField(
  code: String,
  onCodeChange: (String) -> Unit,
  modifier: Modifier = Modifier,
  length: Int = 6,
  label: String? = null,
  autoFocus: Boolean = false,
  enabled: Boolean = true,
) {
  val focusRequester = remember { FocusRequester() }
  var focused by remember { mutableStateOf(false) }
  LaunchedEffect(autoFocus, enabled) {
    if (autoFocus && enabled) focusRequester.requestFocus()
  }
  Box(
    modifier
      .fillMaxWidth()
      .height(56.dp)
  ) {
    BasicTextField(
      value = code,
      onValueChange = { raw ->
        val next = raw.filter { it.isDigit() }.take(length)
        if (next != code) onCodeChange(next)
      },
      enabled = enabled,
      singleLine = true,
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
      cursorBrush = SolidColor(Color.Transparent),
      textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
      modifier = Modifier
        .matchParentSize()
        .focusRequester(focusRequester)
        .onFocusChanged { focused = it.isFocused }
        .alpha(0.02f)
        .semantics { if (label != null) contentDescription = label }
    )
    Row(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      repeat(length) { index ->
        val char = code.getOrNull(index)
        val isNext = focused && code.length < length && index == code.length
        val shape = RoundedCornerShape(PopopxRadiusChip)
        Box(
          Modifier
            .weight(1f)
            .height(56.dp)
            .clip(shape)
            .background(PopopxSurface)
            .border(
              PopopxSize.hairline,
              if (isNext) PopopxBrand else PopopxHairlineStrong,
              shape
            ),
          contentAlignment = Alignment.Center
        ) {
          Text(
            char?.toString() ?: "",
            style = PopopxTypeScale.headline,
            color = MaterialTheme.colors.onSurface
          )
        }
      }
    }
  }
}

/**
 * Slide-to-commit with the same geometry on both platforms: 56dp track, 48dp thumb,
 * armed at 85%, mirrored on RTL, and a semantics `onClick` so assistive tech can commit.
 */
@Composable
fun PopopxSlideToConfirm(
  title: String,
  confirmedTitle: String,
  onConfirm: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  tint: Color = PopopxBrand,
  ink: Color = PopopxOnBrand,
) {
  val haptics = LocalHapticFeedback.current
  val reduced = popopxReducedMotion()
  val direction = LocalLayoutDirection.current
  val scope = rememberCoroutineScope()
  var fraction by remember { mutableStateOf(0f) }
  var armed by remember { mutableStateOf(false) }
  var lastStep by remember { mutableStateOf(0) }
  var fired by remember { mutableStateOf(false) }
  var widthPx by remember { mutableStateOf(0f) }
  val thumb = 48.dp
  val inset = 4.dp
  val shape = RoundedCornerShape(PopopxRadiusControl)

  fun release() {
    armed = false
    lastStep = 0
    if (reduced) {
      fraction = 0f
    } else {
      scope.launch {
        animate(fraction, 0f, animationSpec = PopopxSnappySpring) { value, _ -> fraction = value }
      }
    }
  }

  Box(
    modifier
      .fillMaxWidth()
      .height(56.dp)
      .clip(shape)
      .background(PopopxSurface)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .onSizeChanged { widthPx = it.width.toFloat() }
      .then(
        if (enabled) Modifier.semantics {
          contentDescription = title
          onClick {
            if (!fired) {
              fired = true
              onConfirm()
            }
            true
          }
        } else Modifier
      )
  ) {
    Canvas(Modifier.matchParentSize()) {
      val insetPx = inset.toPx()
      val travel = (size.width - thumb.toPx() - insetPx * 2).coerceAtLeast(1f)
      val extent = insetPx * 2 + thumb.toPx() + travel * fraction
      val topLeft =
        if (direction == LayoutDirection.Rtl) Offset(size.width - extent, 0f) else Offset.Zero
      drawRoundRect(
        color = tint.copy(alpha = if (enabled) 0.18f else 0.08f),
        topLeft = topLeft,
        size = Size(extent, size.height),
        cornerRadius = CornerRadius(size.height / 2f)
      )
    }
    Text(
      text = if (fraction >= 0.5f) confirmedTitle else title,
      style = PopopxTypeScale.headline,
      color = if (enabled) MaterialTheme.colors.onSurface else PopopxLabelHint,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier
        .align(Alignment.Center)
        .padding(horizontal = 60.dp)
    )
    Box(
      Modifier
        .offset {
          val insetPx = inset.roundToPx()
          val travel = (widthPx - thumb.toPx() - insetPx * 2).coerceAtLeast(1f)
          val x = if (direction == LayoutDirection.Rtl) {
            widthPx - thumb.toPx() - insetPx - travel * fraction
          } else {
            insetPx + travel * fraction
          }
          IntOffset(x.toInt(), insetPx)
        }
        .size(thumb)
        .clip(CircleShape)
        .background(if (armed) tint else tint.copy(alpha = if (enabled) 0.16f else 0.08f))
        .then(
          if (enabled) Modifier.pointerInput(direction) {
            detectHorizontalDragGestures(
              onDragEnd = {
                if (fraction >= 0.85f) {
                  fraction = 1f
                  armed = false
                  if (!fired) {
                    fired = true
                    onConfirm()
                  }
                } else {
                  release()
                }
              },
              onDragCancel = { release() },
              onHorizontalDrag = { change, dragAmount ->
                change.consume()
                val insetPx = inset.toPx()
                val travel = (widthPx - thumb.toPx() - insetPx * 2).coerceAtLeast(1f)
                val signed = if (direction == LayoutDirection.Rtl) -dragAmount else dragAmount
                fraction = (fraction + signed / travel).coerceIn(0f, 1f)
                val step = (fraction * 3f).toInt()
                if (step > lastStep) {
                  lastStep = step
                  haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                if (fraction >= 0.85f && !armed) {
                  armed = true
                  haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                } else if (fraction < 0.85f) {
                  armed = false
                }
              }
            )
          } else Modifier
        ),
      contentAlignment = Alignment.Center
    ) {
      AutoMirroredIcon(
        painterResource(MR.images.ic_chevron_right),
        null,
        Modifier.size(PopopxSize.iconM),
        tint = if (armed) ink else tint
      )
    }
  }
}

/**
 * One-shot latch (`PopopxScanLatch.swift:335-340`): the first [take] wins and every later call is
 * refused. There is deliberately no reset — re-arming inside a dismiss window is exactly how a second
 * accepted scan would start a second flow behind the closing sheet.
 */
class PopopxScanLatch {
  var isSpent: Boolean = false
    private set

  fun take(): Boolean {
    if (isSpent) return false
    isSpent = true
    return true
  }
}

/**
 * Camera-frame admission for one QR verification (`ScanCodeView.swift:20-75`): at most one verify in
 * flight, at most one attempt per code, and a spent latch once a code verifies. The Android scanner
 * re-hands every frame it did not accept, so without the per-code memory a wrong code would re-alert
 * once a second behind the alert dialog.
 */
class PopopxScanGate {
  var verifying by mutableStateOf(false)
    private set
  var attemptedCode by mutableStateOf<String?>(null)
    private set
  private val done = PopopxScanLatch()

  /** True when this frame may start a verification; the code is recorded before the caller suspends. */
  fun begin(text: String): Boolean {
    if (verifying || done.isSpent || attemptedCode == text) return false
    verifying = true
    attemptedCode = text
    return true
  }

  /** Settles the flight. A failed verdict re-arms the gate for a *different* code; success spends it. */
  fun finish(success: Boolean) {
    verifying = false
    if (success) done.take()
  }
}
