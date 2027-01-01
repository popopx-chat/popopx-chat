package chat.popopx.common.live

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.commerce.PopopxTipLeaderboardEntry
import chat.popopx.common.commerce.PopopxTipResult
import chat.popopx.common.commerce.PopopxUnlockResult
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxSegmentOpenResult
import chat.popopx.common.platform.BackHandler
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.chatModel
import chat.popopx.common.tips.popopxRelaySizeText
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxGreen
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnSuccess
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LiveDark = Color(0xFF08090F)
private val LivePanel = Color(0xFF151824)
private val LiveAccent = Color(0xFF7C8CFF)

private const val LIVE_PREFETCH_AHEAD = 2
private const val LIVE_READY_LOOKBACK = 24
private const val LIVE_SYNC_REQUEST_RETRY_MS = 1_200L
private const val MAX_VIEWER_SYNC_REQUESTS = 4
private const val LIVE_SYNC_STALL_MS = 1_400L

/**
 * Drives one remote stage speaker on the main thread: aligns to the host-synced latest sequence, consumes cached
 * plaintext immediately, and overlaps bounded background prefetches so downloads keep up with live segments.
 */
private fun driveStageSeat(
  scope: CoroutineScope,
  hub: PopopxLiveRoomHub,
  sessionId: String,
  viewerId: String,
  speakerId: String,
  now: Long,
  latest: Int,
  seqs: MutableMap<String, Int>,
  failedAt: MutableMap<String, Long>,
  segments: MutableMap<String, ByteArray>,
  prefetchJobs: MutableMap<String, Job>,
) {
  if (latest < 0) return
  val previous = seqs[speakerId] ?: -1
  val cachedLookup: (Int) -> ByteArray? = { seq ->
    hub.cachedStageSpeakerSegment(sessionId, viewerId, speakerId, seq)
  }
  val isCached: (Int) -> Boolean = { seq -> cachedLookup(seq) != null }
  val locatorReady: (Int) -> Boolean = { seq ->
    hub.hasStageSegmentLocator(sessionId, speakerId, seq)
  }
  val target = PopopxLiveStagePlaybackPolicy.choosePlaybackTarget(
    previous = previous,
    latest = latest,
    cached = isCached,
    locatorReady = locatorReady,
  )
  var consumed = previous
  if (target != null && target > previous) {
    val cached = cachedLookup(target)
    if (cached != null) {
      segments[speakerId] = cached
      seqs[speakerId] = target
      consumed = target
      failedAt.remove("$speakerId|$target")
    }
  }
  val jump = PopopxLiveStagePlaybackPolicy.needsJump(consumed, latest)
  val inFlight = HashSet<Int>()
  val prefix = "$speakerId|"
  for ((key, job) in prefetchJobs) {
    if (key.startsWith(prefix) && job.isActive) {
      key.removePrefix(prefix).toIntOrNull()?.let { inFlight.add(it) }
    }
  }
  val capacity = (PopopxLiveStagePlaybackPolicy.MAX_IN_FLIGHT - inFlight.size).coerceAtLeast(0)
  val candidates = PopopxLiveStagePlaybackPolicy.prefetchCandidates(
    previous = consumed,
    latest = latest,
    jump = jump,
    cached = isCached,
    locatorReady = locatorReady,
    inFlight = inFlight,
    capacity = capacity,
  ).toMutableList()
  if (candidates.isEmpty() && capacity > 0 && hub.canStageP2P(sessionId, viewerId) &&
    latest > consumed && !isCached(latest) && latest !in inFlight
  ) {
    candidates.add(latest)
  }
  val maxAhead = consumed + PopopxLiveStagePlaybackPolicy.PREFETCH_AHEAD
  for (seq in candidates) {
    if (seq > maxAhead && !jump && seq != latest) continue
    if (seq <= consumed) continue
    val key = "$speakerId|$seq"
    if (prefetchJobs[key]?.isActive == true) continue
    val failedAtMs = failedAt[key] ?: 0L
    if (failedAtMs > 0L && now - failedAtMs < PopopxLiveSegmentClock.RETRY_BACKOFF_MS) continue
    prefetchJobs[key] = scope.launch {
      val result = withContext(Dispatchers.IO) {
        hub.prefetchStageSpeakerSegment(sessionId, viewerId, speakerId, seq)
      }
      prefetchJobs.remove(key)
      if (result is PopopxSegmentOpenResult.Refused) {
        failedAt[key] = commerceNowMs()
      } else {
        failedAt.remove(key)
      }
    }
  }
}
private val LivePink = Color(0xFFFF5C8A)
private val LiveGold = Color(0xFFFFD166)

internal fun popopxLiveIdentity(): Triple<String, String, String> {
  val user = chatModel.currentUser.value
  val name = user?.profile?.displayName?.takeIf { it.isNotBlank() } ?: generalGetString(MR.strings.popopx_live_guest)
  return Triple(PopopxLiveLocalIdentity.liveId(), name, "user")
}

@Composable
private fun rememberLiveDefaultActions(): List<PopopxLiveAction> = remember {
  PopopxLiveActionCatalog.defaults().map { action ->
    val title = when (action.id) {
      "thanks_heart" -> generalGetString(MR.strings.popopx_live_action_thanks_heart)
      "voice_wish" -> generalGetString(MR.strings.popopx_live_action_voice_wish)
      "talent_show" -> generalGetString(MR.strings.popopx_live_action_talent_show)
      "fan_request" -> generalGetString(MR.strings.popopx_live_action_fan_request)
      else -> action.title
    }
    action.copy(title = title)
  }
}

@Composable
private fun LiveChip(text: String, selected: Boolean, onClick: () -> Unit, enabled: Boolean = true) {
  val shape = RoundedCornerShape(14.dp)
  Box(
    Modifier
      .clip(shape)
      .background(if (selected) PopopxBrand else Color.White.copy(alpha = 0.08f), shape)
      .border(1.dp, if (selected) PopopxBrand else Color.White.copy(alpha = 0.18f), shape)
      .clickable(enabled = enabled, onClick = onClick)
      .padding(horizontal = 12.dp, vertical = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = text,
      color = if (selected) PopopxOnBrand else Color.White.copy(alpha = if (enabled) 0.9f else 0.4f),
      fontSize = 13.sp,
      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun LiveActionChip(label: String, onClick: () -> Unit, enabled: Boolean = true) {
  PopopxPressable(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
    Box(
      Modifier
        .fillMaxWidth()
        .background(PopopxBrand, RoundedCornerShape(20.dp))
        .padding(vertical = 13.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text(label, color = PopopxOnBrand, style = PopopxTypeScale.headline, textAlign = TextAlign.Center)
    }
  }
}

@Composable
private fun LiveField(
  value: String,
  onValueChange: (String) -> Unit,
  label: String,
  modifier: Modifier = Modifier,
  numeric: Boolean = false,
  enabled: Boolean = true,
) {
  OutlinedTextField(
    value = value,
    onValueChange = { next ->
      if (numeric) onValueChange(next.filter { it.isDigit() }.take(6)) else onValueChange(next)
    },
    label = { Text(label, color = Color.White.copy(alpha = 0.68f)) },
    singleLine = true,
    enabled = enabled,
    keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
    colors = TextFieldDefaults.outlinedTextFieldColors(
      textColor = Color.White,
      cursorColor = PopopxBrand,
      focusedBorderColor = PopopxBrand,
      unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
    ),
    modifier = modifier,
  )
}

@Composable
private fun LiveTopBar(title: String, onClose: () -> Unit, trailing: @Composable () -> Unit = {}) {
  LiquidGlassTopBar(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    darkOverride = true,
    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
  ) {
    Box(
      Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onClose),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(MR.images.ic_close), null, Modifier.size(22.dp), tint = Color.White)
    }
    Text(
      title,
      color = Color.White,
      style = PopopxTypeScale.headline,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
    )
    trailing()
  }
}

@Composable
private fun xftpNodeDisplayName(node: PopopxXftpNode, ordinal: Int): String =
  if (node.local) PopopxXftpNode.LOCAL_NODE_NAME
  else stringResource(MR.strings.popopx_live_xftp_node_generic, ordinal)

@Composable
private fun LiveXftpNodeCard(
  round: PopopxXftpNodeProbeRound?,
  probing: Boolean,
  selected: PopopxXftpNode?,
  expanded: Boolean,
  onExpandedChange: (Boolean) -> Unit,
  onSelect: (PopopxXftpNode) -> Unit,
  onReprobe: () -> Unit,
) {
  val nodes = round?.nodes.orEmpty()
  val selectedRtt = selected?.let { round?.probes?.get(it.id)?.rttMs }
  LiquidGlassSurface(
    modifier = Modifier.fillMaxWidth(),
    cornerRadius = 22.dp,
    darkOverride = true,
    contentPadding = PaddingValues(14.dp),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          stringResource(MR.strings.popopx_live_xftp_node_title),
          color = Color.White,
          style = PopopxTypeScale.headline,
          modifier = Modifier.weight(1f),
        )
        Text(
          stringResource(MR.strings.popopx_live_xftp_node_reprobe),
          color = if (probing) Color.White.copy(alpha = 0.4f) else LiveAccent,
          fontSize = 12.sp,
          modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = !probing) { onReprobe() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        )
      }
      val summary = when {
        probing -> stringResource(MR.strings.popopx_live_xftp_node_probing)
        selected != null && selectedRtt != null -> {
          val ordinal = nodes.indexOfFirst { it.id == selected.id }.coerceAtLeast(0) + 1
          val name = xftpNodeDisplayName(selected, ordinal)
          if (round?.selected?.id == selected.id) {
            stringResource(MR.strings.popopx_live_xftp_node_auto, name, selectedRtt.toInt())
          } else {
            stringResource(MR.strings.popopx_live_xftp_node_manual, name, selectedRtt.toInt())
          }
        }
        nodes.isEmpty() -> stringResource(MR.strings.popopx_live_xftp_node_empty)
        else -> stringResource(MR.strings.popopx_live_xftp_node_none_healthy)
      }
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(12.dp))
          .clickable(enabled = nodes.isNotEmpty() && !probing) { onExpandedChange(!expanded) }
          .padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          summary,
          color = if (selected != null && !probing) Color.White else Color.White.copy(alpha = 0.72f),
          fontSize = 13.sp,
        )
        if (nodes.isNotEmpty() && !probing) {
          Text(
            stringResource(MR.strings.popopx_live_xftp_node_hint),
            color = Color.White.copy(alpha = 0.52f),
            fontSize = 11.sp,
          )
        }
      }
      if (expanded && nodes.isNotEmpty()) {
        nodes.forEachIndexed { index, node ->
          val probe = round?.probes?.get(node.id)
          val healthy = probe?.healthy == true
          val rtt = probe?.rttMs
          val isSelected = selected?.id == node.id
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(if (isSelected) Color.White.copy(alpha = 0.09f) else Color.Transparent)
              .clickable(enabled = healthy && !probing) { onSelect(node) }
              .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              xftpNodeDisplayName(node, index + 1),
              color = if (healthy) Color.White else Color.White.copy(alpha = 0.45f),
              fontSize = 12.sp,
              modifier = Modifier.weight(1f),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              when {
                healthy && rtt != null -> stringResource(MR.strings.popopx_live_xftp_node_ms, rtt.toInt())
                probing -> stringResource(MR.strings.popopx_live_xftp_node_probing)
                else -> stringResource(MR.strings.popopx_live_xftp_node_unreachable)
              },
              color = if (healthy) PopopxGreen else Color.White.copy(alpha = 0.45f),
              fontSize = 12.sp,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun LiveSettingsBody(
  title: String,
  onTitle: (String) -> Unit,
  frontCamera: Boolean,
  onFrontCamera: (Boolean) -> Unit,
  microphoneEnabled: Boolean,
  onMicrophone: (Boolean) -> Unit,
  paidEntrance: Boolean,
  onPaidEntrance: (Boolean) -> Unit,
  entrancePointsText: String,
  onEntrancePoints: (String) -> Unit,
  qualityPreset: PopopxQualityPreset,
  onQualityPreset: (PopopxQualityPreset) -> Unit,
  p2pSharingEnabled: Boolean,
  onP2pSharing: (Boolean) -> Unit,
  xftpRound: PopopxXftpNodeProbeRound?,
  xftpProbing: Boolean,
  xftpSelectedNode: PopopxXftpNode?,
  xftpExpanded: Boolean,
  onXftpExpandedChange: (Boolean) -> Unit,
  onXftpSelect: (PopopxXftpNode) -> Unit,
  onXftpReprobe: () -> Unit,
  actions: List<PopopxLiveAction>,
  onActionsChange: (List<PopopxLiveAction>) -> Unit,
  chatPolicy: String,
  onChatPolicy: (String) -> Unit,
  groupScoped: Boolean,
  stageMode: PopopxStageMode,
  onStageMode: (PopopxStageMode) -> Unit,
  beautySettings: PopopxLiveBeautySettings,
  beautyPreset: PopopxLiveBeautyPreset?,
  onBeautyChange: (PopopxLiveBeautySettings, PopopxLiveBeautyPreset?) -> Unit,
  startLabel: String,
  onStart: () -> Unit,
  startEnabled: Boolean,
  errorMessage: String?,
) {
  var beautyExpanded by remember { mutableStateOf(false) }
  Column(
    Modifier
      .fillMaxSize()
      .background(
        Brush.verticalGradient(listOf(Color(0xFF131629), Color(0xFF07080D))),
      )
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 14.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 22.dp,
      darkOverride = true,
      contentPadding = PaddingValues(14.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(MR.strings.popopx_live_settings_title), color = Color.White, style = PopopxTypeScale.title2)
        LiveField(title, onTitle, stringResource(MR.strings.popopx_live_title_hint), Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          LiveChip(
            stringResource(MR.strings.popopx_live_camera_front),
            selected = frontCamera,
            onClick = { onFrontCamera(true) },
          )
          LiveChip(
            stringResource(MR.strings.popopx_live_camera_back),
            selected = !frontCamera,
            onClick = { onFrontCamera(false) },
          )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          LiveChip(
            stringResource(if (microphoneEnabled) MR.strings.popopx_live_mic_on else MR.strings.popopx_live_mic_off),
            selected = microphoneEnabled,
            onClick = { onMicrophone(!microphoneEnabled) },
          )
          LiveBeautyButton(
            settings = beautySettings,
            expanded = beautyExpanded,
            onClick = { beautyExpanded = !beautyExpanded },
          )
        }
      }
    }

    if (beautyExpanded) {
      LiveBeautyPanel(
        settings = beautySettings,
        preset = beautyPreset,
        onChange = onBeautyChange,
        onClose = { beautyExpanded = false },
      )
    }

    if (groupScoped) {
      LiquidGlassSurface(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        darkOverride = true,
        contentPadding = PaddingValues(14.dp),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(stringResource(MR.strings.popopx_stage_mode_title), color = Color.White, style = PopopxTypeScale.headline)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LiveChip(
              stringResource(MR.strings.popopx_stage_mode_meeting),
              selected = stageMode == PopopxStageMode.MEETING,
              onClick = { onStageMode(PopopxStageMode.MEETING) },
            )
            LiveChip(
              stringResource(MR.strings.popopx_stage_mode_multi_live),
              selected = stageMode == PopopxStageMode.MULTI_SPEAKER_LIVE,
              onClick = { onStageMode(PopopxStageMode.MULTI_SPEAKER_LIVE) },
            )
          }
        }
      }
    }

    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 22.dp,
      darkOverride = true,
      contentPadding = PaddingValues(14.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(MR.strings.popopx_live_quality_title), color = Color.White, style = PopopxTypeScale.headline)
        PopopxQualityPreset.entries.forEach { preset ->
          LiveChip(
            text = when (preset) {
              PopopxQualityPreset.SMOOTH_480P -> stringResource(MR.strings.popopx_live_quality_smooth)
              PopopxQualityPreset.HD_720P -> stringResource(MR.strings.popopx_live_quality_hd)
              PopopxQualityPreset.ULTRA_1080P -> stringResource(MR.strings.popopx_live_quality_ultra)
            },
            selected = qualityPreset == preset,
            onClick = { onQualityPreset(preset) },
          )
        }
        Text(
          stringResource(MR.strings.popopx_live_scale_hint),
          color = Color.White.copy(alpha = 0.68f),
          fontSize = 11.sp,
        )
        LiveChip(
          stringResource(MR.strings.popopx_live_p2p_toggle),
          selected = p2pSharingEnabled,
          onClick = { onP2pSharing(!p2pSharingEnabled) },
        )
        if (!groupScoped || stageMode == PopopxStageMode.MULTI_SPEAKER_LIVE) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LiveChip(
              stringResource(MR.strings.popopx_live_paid_entry),
              selected = paidEntrance,
              onClick = { onPaidEntrance(!paidEntrance) },
            )
            if (paidEntrance) {
              PopopxLiveRoomHub.defaultEntranceChoices().filter { it > 0 }.forEach { points ->
                LiveChip(
                  "${points}",
                  selected = entrancePointsText == points.toString(),
                  onClick = { onEntrancePoints(points.toString()) },
                )
              }
            }
          }
          if (paidEntrance) {
            LiveField(
              entrancePointsText,
              onEntrancePoints,
              stringResource(MR.strings.popopx_live_entrance_points),
              Modifier.fillMaxWidth(),
              numeric = true,
            )
          }
        }
      }
    }

    LiveXftpNodeCard(
      round = xftpRound,
      probing = xftpProbing,
      selected = xftpSelectedNode,
      expanded = xftpExpanded,
      onExpandedChange = onXftpExpandedChange,
      onSelect = onXftpSelect,
      onReprobe = onXftpReprobe,
    )

    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 22.dp,
      darkOverride = true,
      contentPadding = PaddingValues(14.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(MR.strings.popopx_live_actions_title), color = Color.White, style = PopopxTypeScale.headline)
        actions.forEachIndexed { index, action ->
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LiveField(
              action.title,
              { next -> onActionsChange(actions.toMutableList().also { it[index] = action.copy(title = next.take(24)) }) },
              stringResource(MR.strings.popopx_live_action_title_hint),
              Modifier.weight(1.4f),
            )
            LiveField(
              action.pricePoints.toString(),
              { next ->
                val price = next.toIntOrNull()?.coerceIn(1, 100_000) ?: 1
                onActionsChange(actions.toMutableList().also { it[index] = action.copy(pricePoints = price) })
              },
              stringResource(MR.strings.popopx_live_action_price_hint),
              Modifier.weight(0.8f),
              numeric = true,
            )
            if (actions.size > PopopxLiveActionCatalog.MIN_ACTIONS) {
              Text(
                stringResource(MR.strings.popopx_live_action_remove),
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 11.sp,
                modifier = Modifier.clickable {
                  onActionsChange(actions.toMutableList().also { it.removeAt(index) })
                },
              )
            }
          }
        }
        if (actions.size < PopopxLiveActionCatalog.MAX_ACTIONS) {
          LiveChip(
            stringResource(MR.strings.popopx_live_action_add),
            selected = false,
            onClick = {
              val next = PopopxLiveAction(
                id = "custom_${actions.size + 1}_${commerceNowMs()}",
                title = generalGetString(MR.strings.popopx_live_action_default_wish),
                pricePoints = 30,
                durationSeconds = 30,
              )
              onActionsChange(actions + next)
            },
          )
        }
      }
    }

    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 22.dp,
      darkOverride = true,
      contentPadding = PaddingValues(14.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          LiveChip(
            stringResource(MR.strings.popopx_live_chat_policy_everyone),
            selected = chatPolicy != PopopxLiveChatPolicy.PAID_ONLY,
            onClick = { onChatPolicy(PopopxLiveChatPolicy.EVERYONE) },
          )
          LiveChip(
            stringResource(MR.strings.popopx_live_chat_policy_paid),
            selected = chatPolicy == PopopxLiveChatPolicy.PAID_ONLY,
            onClick = { onChatPolicy(PopopxLiveChatPolicy.PAID_ONLY) },
          )
        }
      }
    }

    if (errorMessage != null) {
      Text(errorMessage, color = Color(0xFFFFB4AB), style = PopopxTypeScale.caption)
    }
    LiveActionChip(startLabel, onStart, startEnabled)
    Spacer(Modifier.height(24.dp))
  }
}

@Composable
private fun LiveMessageList(
  messages: List<PopopxLiveChatMessage>,
  modifier: Modifier = Modifier,
) {
  val recent = messages.takeLast(6)
  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(
        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.45f))),
        RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp),
      )
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(5.dp),
  ) {
    if (recent.isEmpty()) {
      Text(
        stringResource(MR.strings.popopx_live_empty_chat),
        color = Color.White.copy(alpha = 0.5f),
        fontSize = 12.sp,
      )
    }
    recent.forEach { message ->
      val bg = if (message.tipHighlight) LiveGold.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f)
      Row(
        Modifier
          .clip(RoundedCornerShape(12.dp))
          .background(bg)
          .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          message.senderName,
          color = if (message.tipHighlight) LiveGold else Color(0xFFB7C4FF),
          fontSize = 12.sp,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
        )
        if (message.tipHighlight && message.tipAmount > 0) {
          Text(
            stringResource(MR.strings.popopx_live_paid_badge, message.tipAmount),
            color = LiveGold,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
              .clip(RoundedCornerShape(8.dp))
              .background(LiveGold.copy(alpha = 0.2f))
              .padding(horizontal = 5.dp, vertical = 1.dp),
          )
        }
        Text(
          message.text,
          color = Color.White.copy(alpha = 0.94f),
          fontSize = 12.sp,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
      }
    }
  }
}

@Composable
private fun LiveChatComposer(
  value: String,
  onValueChange: (String) -> Unit,
  onSend: () -> Unit,
  placeholder: String,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  Row(
    modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    OutlinedTextField(
      value = value,
      onValueChange = { next -> onValueChange(next.take(PopopxLiveChatGate.DEFAULT_MAX_CHARS)) },
      placeholder = { Text(placeholder, color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp) },
      singleLine = true,
      enabled = enabled,
      colors = TextFieldDefaults.outlinedTextFieldColors(
        textColor = Color.White,
        cursorColor = PopopxBrand,
        focusedBorderColor = PopopxBrand,
        unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
      ),
      modifier = Modifier.weight(1f),
    )
    Box(
      Modifier
        .size(44.dp)
        .clip(CircleShape)
        .background(PopopxBrand)
        .clickable(enabled = enabled && value.isNotBlank(), onClick = onSend),
      contentAlignment = Alignment.Center,
    ) {
      Icon(painterResource(MR.images.ic_send), stringResource(MR.strings.popopx_live_chat_send), Modifier.size(20.dp), tint = PopopxOnBrand)
    }
  }
}

@Composable
private fun LiveLeaderboard(entries: List<PopopxTipLeaderboardEntry>, modifier: Modifier = Modifier) {
  if (entries.isEmpty()) return
  LiquidGlassSurface(
    modifier = modifier,
    cornerRadius = 18.dp,
    darkOverride = true,
    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(stringResource(MR.strings.popopx_live_leaderboard_title), color = LiveGold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
      entries.take(3).forEach { entry ->
        Text(
          stringResource(MR.strings.popopx_live_leaderboard_row, entry.senderName, entry.totalAmount),
          color = Color.White.copy(alpha = 0.86f),
          fontSize = 11.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun LiveCueCard(
  cue: PopopxActionCueSnapshot,
  nowMs: Long,
  onComplete: () -> Unit,
  modifier: Modifier = Modifier,
  showComplete: Boolean = true,
) {
  val remaining = ((cue.remainingMs(nowMs) + 999L) / 1000L).coerceAtLeast(0L)
  LiquidGlassSurface(
    modifier = modifier,
    cornerRadius = 20.dp,
    darkOverride = true,
    contentPadding = PaddingValues(12.dp),
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(stringResource(MR.strings.popopx_live_cue_title), color = LiveGold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
      Text(
        stringResource(MR.strings.popopx_live_cue_from, cue.viewerName, cue.actionTitle),
        color = Color.White,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(MR.strings.popopx_live_cue_countdown, remaining.toInt()), color = Color.White.copy(alpha = 0.78f), fontSize = 12.sp)
        if (showComplete) {
          Text(
            stringResource(MR.strings.popopx_live_cue_complete),
            color = PopopxOnSuccess,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
              .clip(RoundedCornerShape(12.dp))
              .background(PopopxGreen.copy(alpha = 0.25f))
              .clickable(onClick = onComplete)
              .padding(horizontal = 10.dp, vertical = 6.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun LiveFloatingHearts(trigger: Long, modifier: Modifier = Modifier) {
  val hearts = remember { mutableStateListOf<Long>() }
  LaunchedEffect(trigger) {
    if (trigger <= 0L) return@LaunchedEffect
    repeat(3) { hearts.add(trigger * 10 + it) }
    delay(1600)
    val cutoff = trigger * 10
    hearts.removeAll { it <= cutoff + 2 }
  }
  Box(modifier) {
    hearts.takeLast(12).forEach { id ->
      val progress = remember(id) { Animatable(0f) }
      LaunchedEffect(id) {
        progress.animateTo(1f, tween(durationMillis = 1400, easing = LinearEasing))
      }
      val p = progress.value
      val horizontal = ((id % 5).toInt() - 2) * 16f
      Text(
        "♥",
        color = LivePink.copy(alpha = (1f - p).coerceIn(0f, 1f)),
        fontSize = (20 + (id % 3).toInt() * 4).sp,
        modifier = Modifier.offset(x = horizontal.dp, y = (-140f * p).dp),
      )
    }
  }
}

@Composable
private fun LiveEffectBanner(payload: PopopxLiveActionTipPayload?, modifier: Modifier = Modifier) {
  var visible by remember(payload?.tipId) { mutableStateOf(payload != null) }
  LaunchedEffect(payload?.tipId) {
    if (payload != null) {
      visible = true
      delay(3000)
      visible = false
    }
  }
  AnimatedVisibility(visible = visible, modifier = modifier) {
    if (payload != null) {
      LiquidGlassSurface(cornerRadius = 20.dp, darkOverride = true, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Text(
            stringResource(MR.strings.popopx_live_tip_effect, payload.senderName, payload.amount),
            color = LiveGold,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
          )
          if (payload.actionTitle.isNotBlank()) {
            Text(
              stringResource(MR.strings.popopx_live_tip_action_prefix, payload.actionTitle),
              color = Color.White.copy(alpha = 0.9f),
              fontSize = 12.sp,
            )
          }
        }
      }
    }
  }
}

private fun mapChatError(result: PopopxLiveChatGateResult): String? = when (result) {
  is PopopxLiveChatGateResult.Allowed, PopopxLiveChatGateResult.Empty -> null
  is PopopxLiveChatGateResult.TooLong -> generalGetString(MR.strings.popopx_live_chat_too_long)
  PopopxLiveChatGateResult.PaidOnly -> generalGetString(MR.strings.popopx_live_chat_paid_only)
  is PopopxLiveChatGateResult.Throttled -> generalGetString(MR.strings.popopx_live_chat_throttled)
}

@Composable
private fun liveP2PStatusText(guard: PopopxLiveP2PGuard?): String = when (guard?.pauseReason) {
  PopopxP2PPauseReason.DISABLED -> stringResource(MR.strings.popopx_live_p2p_status_off)
  PopopxP2PPauseReason.CELLULAR -> stringResource(MR.strings.popopx_live_p2p_status_cellular)
  PopopxP2PPauseReason.LOW_BATTERY -> stringResource(MR.strings.popopx_live_p2p_status_low_battery)
  null -> stringResource(MR.strings.popopx_live_p2p_status_on)
}

@Composable
fun LiveBroadcastView(
  targetKind: String,
  targetId: String,
  groupId: Long = 0L,
  defaultStageMode: PopopxStageMode = PopopxStageMode.MEETING,
  close: () -> Unit,
) {
  val hub = PopopxLiveRoomHub.shared
  val (identity, name, _) = popopxLiveIdentity()
  val hostId = "host.$identity"
  val groupScoped = groupId > 0L || targetKind == "group"
  var title by remember { mutableStateOf("") }
  var frontCamera by remember { mutableStateOf(false) }
  var microphoneEnabled by remember { mutableStateOf(true) }
  var paidEntrance by remember { mutableStateOf(false) }
  var entrancePointsText by remember { mutableStateOf("10") }
  var stageMode by remember(defaultStageMode) { mutableStateOf(defaultStageMode) }
  var qualityPreset by remember { mutableStateOf(PopopxQualityPreset.default) }
  var p2pSharingEnabled by remember { mutableStateOf(true) }
  val defaultActions = rememberLiveDefaultActions()
  var actions by remember { mutableStateOf(defaultActions) }
  var actionEditorError by remember { mutableStateOf<String?>(null) }
  var chatPolicy by remember { mutableStateOf(PopopxLiveChatPolicy.EVERYONE) }
  var xftpRound by remember { mutableStateOf<PopopxXftpNodeProbeRound?>(null) }
  var xftpProbing by remember { mutableStateOf(false) }
  var xftpSelectedNode by remember { mutableStateOf<PopopxXftpNode?>(null) }
  var xftpExpanded by remember { mutableStateOf(false) }
  var xftpProbeNonce by remember { mutableStateOf(0) }
  var errorMessage by remember { mutableStateOf<String?>(null) }
  var sessionId by remember { mutableStateOf(hub.activeHostSession(targetKind, targetId, hostId)) }
  var showActionEditor by remember { mutableStateOf(false) }
  val beautyPrefs = remember { PopopxLiveBeautyPreferences() }
  val initialBeauty = remember { beautyPrefs.read() }
  var beautySettings by remember { mutableStateOf(initialBeauty) }
  var beautyPreset by remember {
    mutableStateOf(beautyPrefs.readPreset() ?: PopopxLiveBeautyPreset.forSettings(initialBeauty))
  }
  var showBeautyPanel by remember { mutableStateOf(false) }
  val updateBeauty: (PopopxLiveBeautySettings, PopopxLiveBeautyPreset?) -> Unit = { next, preset ->
    beautySettings = next
    beautyPreset = preset ?: PopopxLiveBeautyPreset.forSettings(next)
    beautyPrefs.write(next, preset ?: PopopxLiveBeautyPreset.forSettings(next))
  }
  val announcer = rememberPopopxLiveAnnouncer()
  val scope = rememberCoroutineScope()

  LaunchedEffect(sessionId, xftpProbeNonce) {
    if (sessionId != null) return@LaunchedEffect
    xftpProbing = true
    try {
      val round = withContext(Dispatchers.IO) {
        val nodes = PopopxXftpNodeSelector.loadConfiguredNodes()
        PopopxXftpNodeSelector.probe(nodes)
      }
      xftpRound = round
      xftpSelectedNode = round.selected
    } finally {
      xftpProbing = false
    }
  }

  BackHandler(enabled = true) {
    sessionId?.let { active ->
      hub.endLive(active)
      announcer.stop()
    }
    close()
  }

  val sid = sessionId
  if (sid == null) {
    Box(Modifier.fillMaxSize().background(LiveDark).statusBarsPadding().navigationBarsPadding()) {
      Column(Modifier.fillMaxSize()) {
        LiveTopBar(stringResource(MR.strings.popopx_live_title), close)
        LiveSettingsBody(
          title = title,
          onTitle = { title = it.take(48) },
          frontCamera = frontCamera,
          onFrontCamera = { frontCamera = it },
          microphoneEnabled = microphoneEnabled,
          onMicrophone = { microphoneEnabled = it },
          paidEntrance = paidEntrance,
          onPaidEntrance = { paidEntrance = it },
          entrancePointsText = entrancePointsText,
          onEntrancePoints = { entrancePointsText = it },
          qualityPreset = qualityPreset,
          onQualityPreset = { qualityPreset = it },
          p2pSharingEnabled = p2pSharingEnabled,
          onP2pSharing = { p2pSharingEnabled = it },
          xftpRound = xftpRound,
          xftpProbing = xftpProbing,
          xftpSelectedNode = xftpSelectedNode,
          xftpExpanded = xftpExpanded,
          onXftpExpandedChange = { xftpExpanded = it },
          onXftpSelect = { xftpSelectedNode = it },
          onXftpReprobe = { xftpProbeNonce += 1 },
          actions = actions,
          onActionsChange = { actions = it },
          chatPolicy = chatPolicy,
          onChatPolicy = { chatPolicy = it },
          groupScoped = groupScoped,
          stageMode = stageMode,
          onStageMode = { stageMode = it },
          beautySettings = beautySettings,
          beautyPreset = beautyPreset,
          onBeautyChange = updateBeauty,
          startLabel = stringResource(MR.strings.popopx_live_start),
          onStart = {
            val cleanTitle = title.trim().ifEmpty { generalGetString(MR.strings.popopx_live_title_default) }
            val points = entrancePointsText.toIntOrNull() ?: 0
            val paidAllowed = !groupScoped || stageMode == PopopxStageMode.MULTI_SPEAKER_LIVE
            val effectivePaid = paidEntrance && paidAllowed
            val validation = PopopxLiveActionCatalog.validate(actions)
            when {
              effectivePaid && points <= 0 -> errorMessage = generalGetString(MR.strings.popopx_live_entrance_invalid)
              validation.isNotEmpty() -> errorMessage = generalGetString(MR.strings.popopx_live_actions_invalid)
              else -> {
                val config = PopopxLiveSessionConfig(
                  sessionId = "live_${commerceNowMs()}_${identity.hashCode().toUInt()}",
                  title = cleanTitle,
                  hostId = hostId,
                  hostName = name,
                  targetKind = targetKind,
                  targetId = targetId,
                  qualityPreset = qualityPreset.wireValue,
                  cameraFront = frontCamera,
                  microphoneEnabled = microphoneEnabled,
                  requiresPoints = effectivePaid,
                  entrancePoints = if (effectivePaid) points else 0,
                  chatPolicy = chatPolicy,
                  actions = actions,
                  groupId = if (groupScoped) groupId else 0L,
                  stageMode = if (groupScoped) stageMode.wireValue else "",
                )
                if (config.validate().isNotEmpty()) {
                  errorMessage = config.validate().joinToString("; ")
                } else {
                  val selectedNode = xftpSelectedNode ?: xftpRound?.selected
                  val fallbackNodes = if (selectedNode == null) emptyList() else {
                    xftpRound?.ranked.orEmpty()
                      .filter { it.id != selectedNode.id }
                      .take(PopopxLiveAnnouncement.MAX_ANNOUNCEMENT_FALLBACK_NODES)
                  }
                  val created = hub.startLive(
                    config,
                    xftpNode = selectedNode,
                    xftpFallbackNodes = fallbackNodes,
                  )
                  if (created == null) {
                    errorMessage = generalGetString(MR.strings.popopx_live_start_failed)
                  } else {
                    if (!p2pSharingEnabled) hub.setBandwidthSharingEnabled(config.sessionId, false)
                    errorMessage = null
                    sessionId = config.sessionId
                  }
                }
              }
            }
          },
          startEnabled = !xftpProbing,
          errorMessage = errorMessage,
        )
      }
    }
    return
  }

  val snapshotFlow: StateFlow<PopopxLiveRoomSnapshot?> = remember(sid) {
    hub.roomState(sid) ?: MutableStateFlow(hub.roomSnapshot(sid))
  }
  val snapshot by snapshotFlow.collectAsState(initial = hub.roomSnapshot(sid))
  var nowMs by remember { mutableStateOf(commerceNowMs()) }
  var chatText by remember { mutableStateOf("") }
  var chatError by remember { mutableStateOf<String?>(null) }
  var lastTipId by remember { mutableStateOf<String?>(null) }
  var likeTrigger by remember { mutableStateOf(0L) }
  val activeCue = snapshot?.activeCue
  val latestActionTip = snapshot?.latestActionTip
  val hostStageSegments = remember(sid) { mutableStateMapOf<String, ByteArray>() }
  val hostStageSeqs = remember(sid) { mutableStateMapOf<String, Int>() }

  LaunchedEffect(sid) {
    while (true) {
      val now = commerceNowMs()
      hub.tick(sid, now)
      if (hub.roomSnapshot(sid)?.activeCue != null) nowMs = now
      delay(500)
    }
  }
  LaunchedEffect(sid, hostId) {
    val prefetchJobs = HashMap<String, Job>()
    val failedAt = HashMap<String, Long>()
    try {
      while (true) {
        val current = hub.roomSnapshot(sid)
        val stage = current?.stage
        val epoch = current?.epochStartMs ?: 0L
        if (stage != null && stage.seats.isNotEmpty() && current?.config?.groupScoped == true && epoch > 0L) {
          val now = commerceNowMs()
          val hostLatest = hub.liveLatestSeq(sid, now)
          val latest = if (hostLatest >= 0) hostLatest else PopopxLiveSegmentClock.latestSeq(epoch, now)
          if (latest >= 0) {
            val activeSpeakers = stage.seats.map { it.speakerId }.toSet()
            prefetchJobs.keys.filter { it.substringBefore('|') !in activeSpeakers }.forEach { key ->
              prefetchJobs.remove(key)?.cancel()
            }
            for (seat in stage.seats) {
              if (seat.speakerId == hostId) continue
              driveStageSeat(
                scope = this,
                hub = hub,
                sessionId = sid,
                viewerId = hostId,
                speakerId = seat.speakerId,
                now = now,
                latest = latest,
                seqs = hostStageSeqs,
                failedAt = failedAt,
                segments = hostStageSegments,
                prefetchJobs = prefetchJobs,
              )
            }
          }
        }
        delay(80)
      }
    } finally {
      prefetchJobs.values.forEach { it.cancel() }
    }
  }
  DisposableEffect(sid) {
    onDispose { announcer.stop() }
  }
  LaunchedEffect(activeCue?.cueId) {
    val cue = activeCue
    if (cue != null) {
      announcer.announce("${cue.viewerName} ${cue.actionTitle}")
    }
  }
  LaunchedEffect(snapshot?.totalLikes) {
    if ((snapshot?.totalLikes ?: 0L) > 0L) likeTrigger = snapshot?.totalLikes ?: 0L
  }
  LaunchedEffect(latestActionTip?.tipId) {
    if (latestActionTip != null && latestActionTip.tipId != lastTipId) {
      lastTipId = latestActionTip.tipId
    }
  }

  Box(Modifier.fillMaxSize().background(LiveDark).statusBarsPadding().navigationBarsPadding()) {
    val broadcastQuality = snapshot?.effectiveQualityPreset ?: snapshot?.config?.resolvedQuality ?: qualityPreset
    val broadcastBitrate = minOf(
      snapshot?.abrState?.targetVideoBitrateBps ?: broadcastQuality.targetBitrateBps,
      broadcastQuality.targetBitrateBps,
    )
    val hostStage = snapshot?.stage
    val hostSeat = hostStage?.seats?.firstOrNull { it.speakerId == hostId }
    val stageRoom = snapshot?.config?.groupScoped == true && hostStage != null && hostStage.seats.isNotEmpty()
    val hostProfile = hostSeat?.effectiveProfile
    val stageHostProfile = hostProfile?.takeIf { stageRoom }
    val hostCapturePreset = when {
      stageHostProfile == null -> broadcastQuality
      stageHostProfile.width >= PopopxQualityPreset.HD_720P.shortEdge -> PopopxQualityPreset.HD_720P
      else -> PopopxQualityPreset.SMOOTH_480P
    }
    val hostCaptureBitrate = PopopxLiveEgressPolicy.capVideoBitrate(
      if (stageHostProfile != null && stageHostProfile.cameraEnabled) {
        stageHostProfile.videoBitrateBps
      } else {
        broadcastBitrate
      },
    )
    PopopxLiveCaptureSurface(
      frontCamera = frontCamera,
      microphoneEnabled = microphoneEnabled && hostSeat?.micMuted != true,
      cameraEnabled = hostSeat?.cameraEnabled ?: true,
      qualityPreset = hostCapturePreset,
      targetVideoBitrateBps = hostCaptureBitrate,
      audioBitrateBps = hostProfile?.audioBitrateBps ?: 32_000,
      shortEdgeOverride = stageHostProfile?.takeIf { it.cameraEnabled && it.width > 0 }?.width,
      beautySettings = beautySettings,
      modifier = Modifier.fillMaxSize(),
      onSegment = { bytes ->
        if (stageRoom) {
          hub.publishStageSpeakerSegment(sid, hostId, bytes)
          scope.launch {
            val next = (hostStageSeqs[hostId] ?: -1) + 1
            hostStageSeqs[hostId] = next
            hostStageSegments[hostId] = bytes
          }
        } else {
          hub.publishHostSegment(sid, bytes)
        }
      },
      onUplinkSample = { delayMs, loss -> hub.reportUplinkSample(sid, delayMs, loss) },
      onAudioEnergyDbfs = { dbfs -> if (stageRoom) hub.observeStageAudioEnergy(sid, hostId, dbfs) },
    )
    Box(
      Modifier.fillMaxSize().background(
        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent, Color.Black.copy(alpha = 0.72f))),
      ),
    )
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
      LiveTopBar(
        title = snapshot?.config?.title ?: generalGetString(MR.strings.popopx_live_title),
        onClose = {
          hub.endLive(sid)
          announcer.stop()
          close()
        },
        trailing = {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
              liveP2PStatusText(snapshot?.p2pGuard),
              color = Color.White,
              fontSize = 11.sp,
              modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .clickable { hub.setBandwidthSharingEnabled(sid, !(snapshot?.p2pSharingEnabled ?: true)) }
                .padding(horizontal = 7.dp, vertical = 3.dp),
            )
            Text(
              stringResource(MR.strings.popopx_live_viewers, snapshot?.viewerCount ?: 0),
              color = Color.White,
              fontSize = 12.sp,
              modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .padding(horizontal = 7.dp, vertical = 3.dp),
            )
            Text(
              stringResource(MR.strings.popopx_live_end),
              color = Color.White,
              fontSize = 12.sp,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFFD94A5C))
                .clickable {
                  hub.endLive(sid)
                  announcer.stop()
                  close()
                }
                .padding(horizontal = 9.dp, vertical = 5.dp),
            )
          }
        },
      )
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
      ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          LiquidGlassSurface(cornerRadius = 16.dp, darkOverride = true, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
            Column {
              Text(
                stringResource(MR.strings.popopx_live_total_tips, snapshot?.totalTips ?: 0),
                color = LiveGold,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
              )
              Text(
                stringResource(MR.strings.popopx_live_likes_count, (snapshot?.totalLikes ?: 0L).toInt()),
                color = Color.White.copy(alpha = 0.8f),
                fontSize = 11.sp,
              )
              snapshot?.abrState?.let { abr ->
                Text(
                  stringResource(MR.strings.popopx_live_abr_line, abr.targetVideoBitrateBps / 1000),
                  color = Color.White.copy(alpha = 0.6f),
                  fontSize = 10.sp,
                )
              }
              snapshot?.let { snap ->
                Text(
                  stringResource(MR.strings.popopx_live_seed_quota_line, snap.seedQuota, snap.effectiveQualityPreset.wireValue),
                  color = Color.White.copy(alpha = 0.6f),
                  fontSize = 10.sp,
                )
                Text(
                  stringResource(
                    MR.strings.popopx_live_p2p_saved_line,
                    popopxRelaySizeText(snap.p2pServedBytes),
                    snap.bandwidthRebatePoints,
                  ),
                  color = LiveGold.copy(alpha = 0.85f),
                  fontSize = 10.sp,
                )
              }
            }
          }
          activeCue?.let { cue ->
            LiveCueCard(
              cue = cue,
              nowMs = nowMs,
              onComplete = {
                hub.completeCue(sid, cue.cueId)
                hub.activateNextCue(sid)
              },
            )
          }
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
          LiveLeaderboard(snapshot?.leaderboard.orEmpty())
          Text(
            stringResource(MR.strings.popopx_live_actions_edit),
            color = Color.White,
            fontSize = 11.sp,
            modifier = Modifier
              .clip(RoundedCornerShape(10.dp))
              .background(Color.White.copy(alpha = 0.12f))
              .clickable { actionEditorError = null; showActionEditor = true }
              .padding(horizontal = 8.dp, vertical = 5.dp),
          )
        }
      }
      Spacer(Modifier.weight(1f))
      if (showActionEditor) {
        LiquidGlassSurface(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
          cornerRadius = 20.dp,
          darkOverride = true,
          contentPadding = PaddingValues(12.dp),
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(MR.strings.popopx_live_actions_title), color = Color.White, style = PopopxTypeScale.headline)
            actions.forEachIndexed { index, action ->
              Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LiveField(action.title, { next -> actions = actions.toMutableList().also { it[index] = action.copy(title = next.take(24)) } }, generalGetString(MR.strings.popopx_live_action_title_hint), Modifier.weight(1.4f))
                LiveField(action.pricePoints.toString(), { next ->
                  val price = next.toIntOrNull()?.coerceIn(1, 100_000) ?: 1
                  actions = actions.toMutableList().also { it[index] = action.copy(pricePoints = price) }
                }, generalGetString(MR.strings.popopx_live_action_price_hint), Modifier.weight(0.8f), numeric = true)
              }
            }
            if (actionEditorError != null) {
              Text(actionEditorError ?: "", color = Color(0xFFFFB4AB), fontSize = 11.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              LiveChip(stringResource(MR.strings.popopx_live_action_add), false, {
                if (actions.size < PopopxLiveActionCatalog.MAX_ACTIONS) {
                  actionEditorError = null
                  actions = actions + PopopxLiveAction("custom_${actions.size + 1}_${commerceNowMs()}", generalGetString(MR.strings.popopx_live_action_default_wish), 30)
                }
              })
              LiveChip(generalGetString(MR.strings.ok), true, {
                if (PopopxLiveActionCatalog.validate(actions).isEmpty()) {
                  hub.updateActions(sid, actions)
                  actionEditorError = null
                  showActionEditor = false
                } else {
                  actionEditorError = generalGetString(MR.strings.popopx_live_actions_invalid)
                }
              })
            }
          }
        }
      }
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        LiveChip(
          stringResource(MR.strings.popopx_live_camera_front),
          selected = frontCamera,
          onClick = {
            if (!frontCamera) {
              frontCamera = true
              hub.changeCamera(sid, true)
            }
          },
        )
        LiveChip(
          stringResource(MR.strings.popopx_live_camera_back),
          selected = !frontCamera,
          onClick = {
            if (frontCamera) {
              frontCamera = false
              hub.changeCamera(sid, false)
            }
          },
        )
        LiveBeautyButton(
          settings = beautySettings,
          expanded = showBeautyPanel,
          onClick = { showBeautyPanel = !showBeautyPanel },
          compact = true,
        )
      }
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        LiveChip(
          stringResource(MR.strings.popopx_live_chat_policy_everyone),
          selected = snapshot?.config?.chatPolicy != PopopxLiveChatPolicy.PAID_ONLY,
          onClick = { hub.changeChatPolicy(sid, PopopxLiveChatPolicy.EVERYONE) },
        )
        LiveChip(
          stringResource(MR.strings.popopx_live_chat_policy_paid),
          selected = snapshot?.config?.chatPolicy == PopopxLiveChatPolicy.PAID_ONLY,
          onClick = { hub.changeChatPolicy(sid, PopopxLiveChatPolicy.PAID_ONLY) },
        )
        Spacer(Modifier.weight(1f))
        Box(
          Modifier.size(46.dp).clip(CircleShape).background(LivePink.copy(alpha = 0.28f)).clickable {
            hub.recordLike(sid, hostId, 1)
          },
          contentAlignment = Alignment.Center,
        ) {
          Text("♥", color = LivePink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
      }
      if (stageRoom) {
        PopopxStagePanel(
          sessionId = sid,
          snapshot = hostStage,
          isHost = true,
          localSpeakerId = hostId,
          localDisplayName = name,
          messages = snapshot?.messages.orEmpty(),
          playbackSegments = hostStageSegments,
          playbackSeq = hostStageSeqs,
          canPlay = true,
          onlineViewerIds = snapshot?.onlineViewerIds.orEmpty(),
          beautySettings = beautySettings,
          beautyPreset = beautyPreset,
          onBeautyChange = updateBeauty,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
      } else {
        Box(Modifier.fillMaxWidth().height(170.dp)) {
          LiveMessageList(
            snapshot?.messages.orEmpty(),
            Modifier.align(Alignment.BottomStart).padding(horizontal = 8.dp),
          )
          LiveFloatingHearts(likeTrigger, Modifier.align(Alignment.BottomEnd).padding(end = 64.dp, bottom = 24.dp))
        }
      }
      LiveChatComposer(
        value = chatText,
        onValueChange = {
          chatText = it
          chatError = null
        },
        onSend = {
          val outcome = hub.sendHostChat(sid, chatText)
          chatError = mapChatError(outcome.result)
          if (outcome.message != null) chatText = ""
        },
        placeholder = stringResource(MR.strings.popopx_live_chat_hint),
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp).imePadding(),
      )
      if (chatError != null) {
        Text(chatError ?: "", color = Color(0xFFFFB4AB), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 14.dp))
      }
      Spacer(Modifier.height(8.dp))
    }
    if (showBeautyPanel) {
      LiveBeautyPanel(
        settings = beautySettings,
        preset = beautyPreset,
        onChange = updateBeauty,
        onClose = { showBeautyPanel = false },
        compact = true,
        modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 8.dp),
      )
    }
    LiveEffectBanner(latestActionTip, Modifier.align(Alignment.TopCenter).padding(top = 150.dp))
  }
}

@Composable
fun LiveViewerSheet(
  sessionId: String,
  close: () -> Unit,
) {
  val hub = PopopxLiveRoomHub.shared
  val (identity, name, _) = popopxLiveIdentity()
  val viewerId = "viewer.$identity"
  val ledger = ComputePointLedger.shared
  var handle by remember(sessionId, viewerId) { mutableStateOf<PopopxLiveViewerHandle?>(null) }
  var gateRev by remember { mutableStateOf(0) }
  var nowMs by remember { mutableStateOf(commerceNowMs()) }
  var chatText by remember { mutableStateOf("") }
  var chatError by remember { mutableStateOf<String?>(null) }
  var tipMessage by remember { mutableStateOf<String?>(null) }
  var selectedActionId by remember { mutableStateOf<String?>(null) }
  var likeTrigger by remember { mutableStateOf(0L) }
  var lastOpenedBytes by remember { mutableStateOf(0) }
  var playbackStateText by remember { mutableStateOf<String?>(null) }
  var playbackSegment by remember { mutableStateOf<ByteArray?>(null) }
  var playbackSegmentIndex by remember { mutableStateOf(-1) }
  var nextSegmentSeq by remember(sessionId, viewerId) { mutableStateOf(0) }
  var balance by remember { mutableStateOf(ledger.balance()) }
  val stageSegments = remember(sessionId) { mutableStateMapOf<String, ByteArray>() }
  val stageSeqs = remember(sessionId) { mutableStateMapOf<String, Int>() }
  val scope = rememberCoroutineScope()
  var selectedSpeakerId by remember(sessionId) { mutableStateOf<String?>(null) }
  val beautyPrefs = remember { PopopxLiveBeautyPreferences() }
  val initialBeauty = remember { beautyPrefs.read() }
  var beautySettings by remember { mutableStateOf(initialBeauty) }
  var beautyPreset by remember {
    mutableStateOf(beautyPrefs.readPreset() ?: PopopxLiveBeautyPreset.forSettings(initialBeauty))
  }
  val updateBeauty: (PopopxLiveBeautySettings, PopopxLiveBeautyPreset?) -> Unit = { next, preset ->
    beautySettings = next
    beautyPreset = preset ?: PopopxLiveBeautyPreset.forSettings(next)
    beautyPrefs.write(next, preset ?: PopopxLiveBeautyPreset.forSettings(next))
  }

  val snapshotFlow: StateFlow<PopopxLiveRoomSnapshot?> = remember(sessionId) {
    hub.roomState(sessionId) ?: MutableStateFlow(hub.roomSnapshot(sessionId))
  }
  val snapshot by snapshotFlow.collectAsState(initial = hub.roomSnapshot(sessionId))
  val mountedAtMs = remember(sessionId) { commerceNowMs() }
  val exitGuard = remember(sessionId) { PopopxLiveViewerExitGuard(sessionId, mountedAtMs) }

  LaunchedEffect(sessionId, snapshot?.config?.sessionId, snapshot?.active, snapshot?.endedAtMs) {
    val current = snapshot ?: return@LaunchedEffect
    if (exitGuard.observe(
        roomSessionId = current.config.sessionId,
        active = current.active,
        endedAtMs = current.endedAtMs,
        roomCreatedAtMs = current.config.createdAtMs,
      )
    ) {
      close()
    }
  }

  LaunchedEffect(sessionId, viewerId) {
    handle = hub.joinLive(sessionId, viewerId, name)
    gateRev++
  }
  DisposableEffect(sessionId, viewerId) {
    val mountToken = hub.retainViewerSheet(sessionId, viewerId)
    onDispose {
      hub.releaseViewerSheet(sessionId, viewerId, mountToken)
    }
  }
  LaunchedEffect(sessionId) {
    var lastGate: PopopxLiveGateState? = null
    while (true) {
      val now = commerceNowMs()
      hub.tick(sessionId, now)
      val gate = hub.viewerGateState(sessionId, viewerId)
      if (gate != lastGate) {
        lastGate = gate
        gateRev++
      }
      if (gate is PopopxLiveGateState.Preview || hub.roomSnapshot(sessionId)?.activeCue != null) {
        nowMs = now
      }
      val latestBalance = ledger.balance()
      if (latestBalance != balance) balance = latestBalance
      delay(300)
    }
  }
  LaunchedEffect(sessionId) {
    while (true) {
      hub.flushInteractions(sessionId)
      delay(hub.interactionWindowMs(sessionId).coerceAtLeast(500L))
    }
  }
  val activeHandle = handle
  val gateState = remember(gateRev, activeHandle) { activeHandle?.gate?.state }
  val canPlay = remember(gateRev, activeHandle) { activeHandle?.gate?.canPlay == true }
  LaunchedEffect(sessionId, viewerId, canPlay, activeHandle != null) {
    val prefetchJobs = HashMap<Int, Job>()
    val failedAtMs = HashMap<Int, Long>()
    val failedReason = HashMap<Int, String>()
    var appliedSyncRevision = -1
    var lastLocalSyncReqAt = commerceNowMs()
    var lastProgressAtMs = commerceNowMs()
    var syncReqAttempts = 1
    val requestSyncIfDue: (String, Int, Long) -> Unit = { reason, target, atMs ->
      if (syncReqAttempts <= MAX_VIEWER_SYNC_REQUESTS) {
        val retryDelayMs = minOf(8_000L, LIVE_SYNC_REQUEST_RETRY_MS * syncReqAttempts.coerceAtLeast(1))
        if (atMs - lastLocalSyncReqAt >= retryDelayMs) {
          lastLocalSyncReqAt = atMs
          syncReqAttempts += 1
          val requested = hub.requestLiveSync(sessionId, viewerId, name, atMs)
          Log.i(
            "POPOPX_LIVE",
            "viewer_sync_req_retry session=$sessionId viewer=$viewerId target=$target " +
              "requested=${if (requested) 1 else 0} reason=$reason",
          )
        }
      }
    }
    if (canPlay) {
      val reconnect = hub.reconnectSegmentSeq(sessionId, commerceNowMs())
      if (reconnect >= 0) nextSegmentSeq = reconnect
    }
    try {
      while (true) {
        val now = commerceNowMs()
        val current = hub.roomSnapshot(sessionId)
        val syncRevision = hub.syncRevision(sessionId)
        if (syncRevision > 0 && syncRevision != appliedSyncRevision) {
          appliedSyncRevision = syncRevision
          val syncTarget = current?.syncFileIndex?.takeIf { it >= 0 }
          val reconnect = hub.reconnectSegmentSeq(sessionId, now)
          if (playbackSegmentIndex < 0) {
            prefetchJobs.values.forEach { it.cancel() }
            prefetchJobs.clear()
            failedAtMs.clear()
            failedReason.clear()
            nextSegmentSeq = syncTarget ?: reconnect
          } else {
            val target = syncTarget ?: reconnect
            if (target > playbackSegmentIndex + PopopxLiveSegmentClock.RECONNECT_JUMP_THRESHOLD) {
              prefetchJobs.values.forEach { it.cancel() }
              prefetchJobs.clear()
              failedAtMs.clear()
              failedReason.clear()
              nextSegmentSeq = target
              lastProgressAtMs = now
            } else {
              nextSegmentSeq = maxOf(nextSegmentSeq, target)
            }
          }
          Log.i(
            "POPOPX_LIVE",
            "viewer_sync_applied session=$sessionId viewer=$viewerId revision=$syncRevision " +
              "target=${syncTarget ?: -1} reconnect=$reconnect playback=$playbackSegmentIndex next=$nextSegmentSeq",
          )
        }
        if (current?.config?.groupScoped == true) {
          if (prefetchJobs.isNotEmpty()) {
            prefetchJobs.values.forEach { it.cancel() }
            prefetchJobs.clear()
          }
          if (playbackStateText != null) playbackStateText = null
          delay(120)
          continue
        }
        if (!canPlay) {
          if (prefetchJobs.isNotEmpty()) {
            prefetchJobs.values.forEach { it.cancel() }
            prefetchJobs.clear()
          }
          delay(120)
          continue
        }
        val deterministic = current?.deterministicSegments == true
        val computedLatest = hub.liveLatestSeq(sessionId, now)
        val syncTargetSeq = hub.liveSyncTargetSeq(sessionId, now) ?: -1
        val latest = maxOf(computedLatest, syncTargetSeq)
        if (latest < 0) {
          requestSyncIfDue("no_latest", -1, now)
          delay(60)
          continue
        }
        val preferred = when {
          syncTargetSeq > playbackSegmentIndex -> syncTargetSeq
          deterministic -> PopopxLiveSegmentClock.nextTargetSeq(nextSegmentSeq, latest)
          else -> latest
        }
        if (preferred < 0) {
          requestSyncIfDue("no_target", -1, now)
          delay(60)
          continue
        }
        var target = preferred
        var cached = hub.cachedViewerSegment(sessionId, viewerId, preferred)
        if (cached == null && deterministic) {
          val preferredHasLocator = hub.hasSegmentLocator(sessionId, preferred)
          val preferredFailed = failedReason.containsKey(preferred) && (failedAtMs[preferred] ?: 0L) > 0L
          if (!preferredHasLocator || preferredFailed) {
            val searchTop = maxOf(preferred, latest)
            val minExclusive = if (preferredFailed) maxOf(playbackSegmentIndex, preferred) else playbackSegmentIndex
            val cachedReady = hub.readyCachedSegmentSeq(
              sessionId,
              viewerId,
              searchTop,
              minExclusive,
              lookback = LIVE_READY_LOOKBACK,
            )
            val locatorReady = hub.readySegmentSeq(
              sessionId,
              searchTop,
              minExclusive,
              lookback = LIVE_READY_LOOKBACK,
            )
            val ready = cachedReady ?: locatorReady
            if (ready == null) {
              if (playbackStateText == "missing object") playbackStateText = null
              val stalled = playbackSegment != null && now - lastProgressAtMs >= LIVE_SYNC_STALL_MS
              if (playbackSegment == null || stalled) {
                requestSyncIfDue("no_ready_segment", preferred, now)
              }
              delay(60)
              continue
            }
            target = ready
            if (target != preferred) {
              cached = hub.cachedViewerSegment(sessionId, viewerId, target)
            }
          }
        }
        if (target <= playbackSegmentIndex) {
          nextSegmentSeq = maxOf(nextSegmentSeq, playbackSegmentIndex + 1)
          delay(40)
          continue
        }
        if (cached != null) {
          playbackSegment = cached
          playbackSegmentIndex = target
          lastOpenedBytes = cached.size
          playbackStateText = null
          nextSegmentSeq = target + 1
          lastProgressAtMs = now
          syncReqAttempts = 1
          failedAtMs.remove(target)
          failedReason.remove(target)
          if (failedAtMs.size > 48) {
            failedAtMs.keys.filter { now - (failedAtMs[it] ?: now) > 30_000L }.forEach { key ->
              failedAtMs.remove(key)
              failedReason.remove(key)
            }
          }
        } else {
          failedReason[target]?.let { reason ->
            if (deterministic && reason == "missing object") {
              if (playbackStateText == "missing object") playbackStateText = null
            } else {
              playbackStateText = reason
            }
          }
        }
        val base = if (cached != null) target + 1 else target
        val maxSeq = if (deterministic) latest else hub.expectedSegmentSeq(sessionId, now)
        if (base >= 0 && base <= maxSeq) {
          val upper = minOf(maxSeq, base + LIVE_PREFETCH_AHEAD)
          val keep = HashSet<Int>()
          for (seq in base..upper) keep.add(seq)
          prefetchJobs.keys.filter { it !in keep }.forEach { key ->
            prefetchJobs.remove(key)?.cancel()
          }
          for (seq in base..upper) {
            if (seq <= playbackSegmentIndex) continue
            if (hub.cachedViewerSegment(sessionId, viewerId, seq) != null) continue
            if (prefetchJobs[seq]?.isActive == true) continue
            if (deterministic && !hub.hasSegmentLocator(sessionId, seq)) continue
            val failedAt = failedAtMs[seq] ?: 0L
            if (failedAt > 0L && now - failedAt < PopopxLiveSegmentClock.RETRY_BACKOFF_MS) continue
            prefetchJobs[seq] = launch {
              val result = withContext(Dispatchers.IO) {
                hub.prefetchViewerSegment(sessionId, viewerId, seq)
              }
              prefetchJobs.remove(seq)
              if (result is PopopxSegmentOpenResult.Refused) {
                failedAtMs[seq] = commerceNowMs()
                failedReason[seq] = result.reason
              } else {
                failedAtMs.remove(seq)
                failedReason.remove(seq)
              }
            }
          }
        } else if (prefetchJobs.isNotEmpty()) {
          prefetchJobs.values.forEach { it.cancel() }
          prefetchJobs.clear()
        }
        delay(60)
      }
    } finally {
      prefetchJobs.values.forEach { it.cancel() }
    }
  }
  LaunchedEffect(sessionId, viewerId, canPlay, activeHandle != null) {
    val prefetchJobs = HashMap<String, Job>()
    val failedAt = HashMap<String, Long>()
    var appliedSyncRevision = -1
    try {
      while (true) {
        val current = hub.roomSnapshot(sessionId)
        val stage = current?.stage
        val epoch = current?.epochStartMs ?: 0L
        val syncRevision = hub.syncRevision(sessionId)
        if (syncRevision > 0 && syncRevision != appliedSyncRevision) {
          appliedSyncRevision = syncRevision
          prefetchJobs.values.forEach { it.cancel() }
          prefetchJobs.clear()
          failedAt.clear()
          Log.i(
            "POPOPX_LIVE",
            "viewer_stage_sync_applied session=$sessionId viewer=$viewerId revision=$syncRevision " +
              "target=${current?.syncFileIndex ?: -1} epoch=${current?.syncEpochStartMs ?: 0L} " +
              "retained_seats=${stageSegments.size}",
          )
        }
        val activeSeatIds = stage?.seats?.map { it.speakerId }?.toSet().orEmpty()
        if (activeSeatIds.isNotEmpty()) {
          stageSegments.keys.filter { it !in activeSeatIds }.forEach { stageSegments.remove(it) }
          stageSeqs.keys.filter { it !in activeSeatIds }.forEach { stageSeqs.remove(it) }
        }
        if (canPlay && activeHandle != null && stage != null && stage.seats.isNotEmpty() &&
          current?.config?.groupScoped == true && epoch > 0L
        ) {
          val now = commerceNowMs()
          val hostLatest = hub.liveLatestSeq(sessionId, now)
          val latest = if (hostLatest >= 0) hostLatest else PopopxLiveSegmentClock.latestSeq(epoch, now)
          if (latest >= 0) {
            val activeSpeakers = stage.seats.map { it.speakerId }.toSet()
            prefetchJobs.keys.filter { it.substringBefore('|') !in activeSpeakers }.forEach { key ->
              prefetchJobs.remove(key)?.cancel()
            }
            for (seat in stage.seats) {
              if (seat.speakerId == viewerId) continue
              driveStageSeat(
                scope = this,
                hub = hub,
                sessionId = sessionId,
                viewerId = viewerId,
                speakerId = seat.speakerId,
                now = now,
                latest = latest,
                seqs = stageSeqs,
                failedAt = failedAt,
                segments = stageSegments,
                prefetchJobs = prefetchJobs,
              )
            }
          }
        } else if (prefetchJobs.isNotEmpty()) {
          prefetchJobs.values.forEach { it.cancel() }
          prefetchJobs.clear()
        }
        delay(80)
      }
    } finally {
      prefetchJobs.values.forEach { it.cancel() }
    }
  }
  LaunchedEffect(snapshot?.totalLikes) {
    val total = snapshot?.totalLikes ?: 0L
    if (total > 0L) likeTrigger = total
  }

  val viewerLocalSeat = snapshot?.stage?.seats?.firstOrNull { it.speakerId == viewerId }
  Box(Modifier.fillMaxSize().background(LiveDark).statusBarsPadding().navigationBarsPadding()) {
    Box(
      Modifier
        .fillMaxSize()
        .background(
          Brush.verticalGradient(listOf(Color(0xFF1C2038), Color(0xFF0A0B12), Color(0xFF181327))),
        ),
    )
    val captureSeat = viewerLocalSeat?.takeIf { canPlay && snapshot?.config?.groupScoped == true }
    if (captureSeat != null) {
      val seatProfile = captureSeat.effectiveProfile
      val capturePreset = if (seatProfile.width >= 720) PopopxQualityPreset.HD_720P else PopopxQualityPreset.SMOOTH_480P
      PopopxLiveCaptureSurface(
        frontCamera = true,
        microphoneEnabled = captureSeat.micMuted != true,
        cameraEnabled = captureSeat.cameraEnabled,
        qualityPreset = capturePreset,
        targetVideoBitrateBps = PopopxLiveEgressPolicy.capVideoBitrate(seatProfile.videoBitrateBps),
        audioBitrateBps = seatProfile.audioBitrateBps,
        shortEdgeOverride = seatProfile.width.takeIf { it > 0 },
        beautySettings = beautySettings,
        modifier = Modifier.size(1.dp).align(Alignment.BottomEnd),
        onSegment = { bytes ->
          hub.publishStageSpeakerSegment(sessionId, viewerId, bytes)
          scope.launch {
            val next = (stageSeqs[viewerId] ?: -1) + 1
            stageSeqs[viewerId] = next
            stageSegments[viewerId] = bytes
          }
        },
        onUplinkSample = { delayMs, loss -> hub.reportUplinkSample(sessionId, delayMs, loss) },
        onAudioEnergyDbfs = { dbfs -> hub.observeStageAudioEnergy(sessionId, viewerId, dbfs) },
      )
    }
    Column(Modifier.fillMaxSize()) {
      LiveTopBar(
        title = snapshot?.config?.title ?: generalGetString(MR.strings.popopx_live_title),
        onClose = close,
        trailing = {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
              liveP2PStatusText(snapshot?.p2pGuard),
              color = Color.White,
              fontSize = 11.sp,
              modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .clickable { hub.setBandwidthSharingEnabled(sessionId, !(snapshot?.p2pSharingEnabled ?: true)) }
                .padding(horizontal = 7.dp, vertical = 3.dp),
            )
            Text(
              stringResource(MR.strings.popopx_live_viewers, snapshot?.viewerCount ?: 0),
              color = Color.White,
              fontSize = 12.sp,
              modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .padding(horizontal = 7.dp, vertical = 3.dp),
            )
          }
        },
      )
      Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
          Column(Modifier.weight(1f)) {
            Text(
              snapshot?.config?.hostName ?: "",
              color = Color.White,
              style = PopopxTypeScale.headline,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              stringResource(MR.strings.popopx_live_streaming),
              color = Color.White.copy(alpha = 0.6f),
              fontSize = 11.sp,
            )
          }
          Column(horizontalAlignment = Alignment.End) {
            Text(
              stringResource(MR.strings.popopx_live_total_tips, snapshot?.totalTips ?: 0),
              color = LiveGold,
              fontSize = 12.sp,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              stringResource(MR.strings.popopx_live_likes_count, (snapshot?.totalLikes ?: 0L).toInt()),
              color = Color.White.copy(alpha = 0.78f),
              fontSize = 11.sp,
            )
            Text(
              stringResource(
                MR.strings.popopx_live_seed_quota_line,
                snapshot?.seedQuota ?: 100,
                (snapshot?.effectiveQualityPreset ?: PopopxQualityPreset.default).wireValue,
              ),
              color = Color.White.copy(alpha = 0.66f),
              fontSize = 10.sp,
            )
            Text(
              stringResource(
                MR.strings.popopx_live_p2p_saved_line,
                popopxRelaySizeText(snapshot?.p2pSavedXftpBytes ?: 0L),
                snapshot?.bandwidthRebatePoints ?: 0,
              ),
              color = LiveGold.copy(alpha = 0.9f),
              fontSize = 10.sp,
            )
          }
        }
        val viewerStage = snapshot?.stage
        val groupStageVisible = snapshot?.config?.groupScoped == true && viewerStage != null && viewerStage.seats.isNotEmpty()
        if (groupStageVisible) {
          PopopxStagePanel(
            sessionId = sessionId,
            snapshot = viewerStage,
            isHost = false,
            localSpeakerId = viewerId,
            localDisplayName = name,
            messages = snapshot?.messages.orEmpty(),
            playbackSegments = stageSegments,
            playbackSeq = stageSeqs,
            canPlay = canPlay,
            beautySettings = beautySettings,
            beautyPreset = beautyPreset,
            onBeautyChange = updateBeauty,
          )
        } else {
          Box(
            Modifier
              .fillMaxWidth()
              .height(160.dp)
              .clip(RoundedCornerShape(24.dp))
              .background(
                Brush.linearGradient(listOf(Color(0xFF232A4A), Color(0xFF131728), Color(0xFF2A1C33))),
              ),
            contentAlignment = Alignment.Center,
          ) {
            val segment = playbackSegment
            if (canPlay && segment != null) {
              PopopxLivePlaybackSurface(
                segment = segment,
                segmentKey = playbackSegmentIndex,
                modifier = Modifier.fillMaxSize(),
              )
            } else {
              Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(
                  painterResource(MR.images.ic_videocam_filled),
                  null,
                  Modifier.size(34.dp),
                  tint = Color.White.copy(alpha = 0.75f),
                )
                Text(
                  if (canPlay) stringResource(MR.strings.popopx_live_stream_placeholder) else stringResource(MR.strings.popopx_live_unlock_title),
                  color = Color.White.copy(alpha = 0.86f),
                  style = PopopxTypeScale.callout,
                )
                if (canPlay && lastOpenedBytes > 0) {
                  Text(
                    stringResource(MR.strings.popopx_live_abr_line, snapshot?.abrState?.targetVideoBitrateBps?.div(1000) ?: 0),
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 11.sp,
                  )
                }
              }
            }
          }
        }
        if (playbackStateText != null && canPlay) {
          Text(playbackStateText ?: "", color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (gateState is PopopxLiveGateState.Preview) {
              val seconds = ((activeHandle?.gate?.previewRemainingMs(nowMs) ?: 0L) + 999L) / 1000L
              LiquidGlassSurface(cornerRadius = 14.dp, darkOverride = true, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                Text(
                  stringResource(MR.strings.popopx_live_preview_countdown, seconds.toInt()),
                  color = LiveGold,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                )
              }
            }
            snapshot?.activeCue?.let { cue ->
              LiveCueCard(cue = cue, nowMs = nowMs, onComplete = {}, showComplete = false)
            }
          }
          Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LiveLeaderboard(snapshot?.leaderboard.orEmpty())
          }
        }
        if (viewerStage != null && viewerStage.resolvedMode == PopopxStageMode.MULTI_SPEAKER_LIVE && viewerStage.seats.isNotEmpty()) {
          Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              stringResource(MR.strings.popopx_stage_target_speaker),
              color = Color.White,
              fontSize = 11.sp,
              fontWeight = FontWeight.SemiBold,
            )
            viewerStage.seats.forEach { seat ->
              LiveChip(
                seat.displayName.ifBlank { seat.speakerId },
                selected = selectedSpeakerId == seat.speakerId,
                onClick = { selectedSpeakerId = if (selectedSpeakerId == seat.speakerId) null else seat.speakerId },
              )
            }
          }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          Text(
            stringResource(MR.strings.popopx_live_tip_title),
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
          )
          LiveChip(
            stringResource(MR.strings.popopx_live_tip_pure),
            selected = selectedActionId == null,
            onClick = { selectedActionId = null },
          )
          (snapshot?.config?.resolvedActions.orEmpty()).forEach { action ->
            LiveChip(
              "${action.title} · ${action.pricePoints}",
              selected = selectedActionId == action.id,
              onClick = { selectedActionId = action.id },
            )
          }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf(1, 5, 20, 100).forEach { amount ->
            LiveChip(
              stringResource(MR.strings.popopx_live_tip_quick, amount),
              selected = false,
              onClick = {
                val action = selectedActionId?.let { id -> snapshot?.config?.resolvedActions?.firstOrNull { it.id == id } }
                val tipAmount = if (action != null) action.pricePoints else amount
                val outcome = hub.sendTip(
                  sessionId,
                  viewerId,
                  name,
                  tipAmount,
                  actionId = action?.id,
                  targetSpeakerId = selectedSpeakerId.orEmpty(),
                )
                balance = ledger.balance()
                when (val result = outcome.result) {
                  is PopopxTipResult.Sent -> tipMessage = generalGetString(MR.strings.popopx_live_tip_sent) + " " + tipAmount
                  is PopopxTipResult.Duplicate -> tipMessage = generalGetString(MR.strings.popopx_live_tip_sent) + " " + tipAmount
                  is PopopxTipResult.Insufficient -> tipMessage = generalGetString(MR.strings.popopx_live_tip_insufficient)
                  is PopopxTipResult.Rejected -> tipMessage = result.reason
                }
              },
            )
          }
        }
        if (tipMessage != null) {
          Text(tipMessage ?: "", color = LiveGold, fontSize = 11.sp)
        }
        Spacer(Modifier.weight(1f))
        if (!groupStageVisible) {
          Box(Modifier.fillMaxWidth().height(150.dp)) {
            LiveMessageList(
              snapshot?.messages.orEmpty(),
              Modifier.align(Alignment.BottomStart),
            )
            LiveFloatingHearts(likeTrigger, Modifier.align(Alignment.BottomEnd).padding(end = 56.dp, bottom = 20.dp))
          }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          LiveChatComposer(
            value = chatText,
            onValueChange = {
              chatText = it
              chatError = null
            },
            onSend = {
              val outcome = hub.sendViewerChat(sessionId, viewerId, chatText)
              chatError = mapChatError(outcome.result)
              if (outcome.message != null) chatText = ""
            },
            placeholder = stringResource(MR.strings.popopx_live_chat_hint),
            modifier = Modifier.weight(1f),
          )
          Box(
            Modifier
              .size(46.dp)
              .clip(CircleShape)
              .background(LivePink.copy(alpha = 0.28f))
              .clickable {
                hub.recordLike(sessionId, viewerId, 1)
                likeTrigger++
              },
            contentAlignment = Alignment.Center,
          ) {
            Text("♥", color = LivePink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
          }
        }
        if (chatError != null) {
          Text(chatError ?: "", color = Color(0xFFFFB4AB), fontSize = 11.sp)
        }
        Spacer(Modifier.height(8.dp))
      }
    }
    if (activeHandle == null && snapshot == null) {
      Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
        Text(
          stringResource(MR.strings.popopx_live_room_unavailable),
          color = Color.White,
          style = PopopxTypeScale.title2,
          textAlign = TextAlign.Center,
          modifier = Modifier.padding(24.dp),
        )
      }
    }
    if (activeHandle != null && !canPlay) {
      Box(
        Modifier
          .fillMaxSize()
          .background(Color.Black.copy(alpha = 0.48f)),
        contentAlignment = Alignment.Center,
      ) {
        LiquidGlassSurface(
          material = LiquidGlassMaterial.Frosted,
          modifier = Modifier.padding(horizontal = 22.dp),
          cornerRadius = 26.dp,
          darkOverride = true,
          contentPadding = PaddingValues(20.dp),
        ) {
          Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(painterResource(MR.images.ic_lock_filled), null, Modifier.size(34.dp), tint = Color.White)
            Text(
              stringResource(MR.strings.popopx_live_unlock_title),
              color = Color.White,
              style = PopopxTypeScale.title2,
            )
            val required = activeHandle?.gate?.requiredPoints ?: 0
            Text(
              stringResource(MR.strings.popopx_live_unlock_offer, required),
              color = Color.White.copy(alpha = 0.86f),
              style = PopopxTypeScale.callout,
              textAlign = TextAlign.Center,
            )
            Text(
              stringResource(MR.strings.popopx_live_unlock_balance, balance),
              color = Color.White.copy(alpha = 0.65f),
              fontSize = 12.sp,
            )
            when (gateState) {
              is PopopxLiveGateState.Insufficient -> Text(
                stringResource(MR.strings.popopx_live_unlock_insufficient, gateState.balance, gateState.required),
                color = Color(0xFFFFB4AB),
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
              )
              is PopopxLiveGateState.Failed -> Text(
                stringResource(MR.strings.popopx_live_unlock_failed),
                color = Color(0xFFFFB4AB),
                fontSize = 12.sp,
              )
              else -> Unit
            }
            LiveActionChip(
              label = stringResource(MR.strings.popopx_live_unlock_confirm, required),
              onClick = {
                hub.unlockViewer(sessionId, viewerId)
                balance = ledger.balance()
                gateRev++
              },
            )
            Text(
              generalGetString(MR.strings.cancel_verb),
              color = Color.White.copy(alpha = 0.7f),
              modifier = Modifier.clickable(onClick = close).padding(6.dp),
            )
          }
        }
      }
    }
    LiveEffectBanner(snapshot?.latestActionTip, Modifier.align(Alignment.TopCenter).padding(top = 140.dp))
  }
}


@Composable
fun PopopxDiscoverLiveRow() {
  val hub = PopopxLiveRoomHub.shared
  val (identity, _, _) = popopxLiveIdentity()
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(1000)
      tick++
    }
  }
  val rooms = remember(tick) { hub.activeRooms() }
  Column(
    Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      cornerRadius = 20.dp,
      darkOverride = true,
      contentPadding = PaddingValues(14.dp),
    ) {
      Row(
        Modifier.fillMaxWidth().clickable {
          ModalManager.fullscreen.showCustomModal { close ->
            LiveBroadcastView(targetKind = "discover", targetId = "discover", close = close)
          }
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(painterResource(MR.images.ic_videocam_filled), null, Modifier.size(24.dp), tint = LiveAccent)
        Column(Modifier.weight(1f)) {
          Text(generalGetString(MR.strings.popopx_live_discover_entry), color = Color.White, style = PopopxTypeScale.headline)
          Text(generalGetString(MR.strings.popopx_live_host_entry), color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp)
        }
      }
    }
    if (rooms.isNotEmpty()) {
      Text(generalGetString(MR.strings.popopx_live_active_rooms), color = Color.White.copy(alpha = 0.8f), style = PopopxTypeScale.caption)
      rooms.forEach { room ->
        LiquidGlassSurface(
          modifier = Modifier.fillMaxWidth(),
          cornerRadius = 16.dp,
          darkOverride = true,
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        ) {
          Row(
            Modifier.fillMaxWidth().clickable {
              ModalManager.fullscreen.showCustomModal { close ->
                LiveViewerSheet(sessionId = room.config.sessionId, close = close)
              }
            },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text("●", color = LivePink, fontSize = 12.sp)
            Column(Modifier.weight(1f)) {
              Text(room.config.title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
              Text(
                room.config.hostName + " · " + stringResource(MR.strings.popopx_live_viewers, room.viewerCount),
                color = Color.White.copy(alpha = 0.62f),
                fontSize = 11.sp,
              )
            }
            if (room.config.paidEntrance) {
              Text(stringResource(MR.strings.popopx_live_paid_badge, room.config.entranceCost), color = LiveGold, fontSize = 11.sp)
            }
          }
        }
      }
    }
  }
}
