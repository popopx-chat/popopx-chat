package chat.popopx.common.profile

import SectionBottomSpacer
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.commerceNewUuid
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.androidAppContext
import chat.popopx.common.platform.showToast
import chat.popopx.common.platform.tmpDir
import chat.popopx.common.secure.popopxSecureDuration
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxToggleRow
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.getBitmapFromUri
import chat.popopx.common.views.helpers.getBitmapFromVideo
import chat.popopx.common.views.helpers.rememberGetMultipleContentsLauncher
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

// The Me page's encrypted-profile builder, ported from `ProfileBuilderView.swift`. The persistence rule is the
// iOS one: `manifest.json` changes only when "Save profile" is tapped, while an imported image/video lands in
// the archive at import time — the "Added …" line says exactly that (iOS `mediaAddedFormat`), and deleting a
// block removes its archived media immediately.
//
// Deliberate deviations from iOS, recorded instead of hidden: no "Safe preview" sheet (the four modes are
// visible in the send sheet, which is the only place they decide what actually goes out), and the anti-spy
// camera switch is a stored flag only — Android has no front-camera watch yet, and the reader says so.

private class PopopxProfileBuilderModel(private val store: PopopxProfileStore) {
  var loading by mutableStateOf(true)
    private set
  var hadDraft by mutableStateOf(false)
    private set
  var profileId by mutableStateOf(commerceNewUuid())
    private set
  var title by mutableStateOf("")
  var subtitle by mutableStateOf("")
  var threshold by mutableStateOf("")
  var sendMode by mutableStateOf(PopopxProfileSendMode.STANDARD)
  var ttlSeconds by mutableStateOf(300)
  var antiSpy by mutableStateOf(false)
  var blocks by mutableStateOf<List<PopopxProfileBlock>>(emptyList())
    private set
  var busy by mutableStateOf(false)
    private set
  var errorText by mutableStateOf<String?>(null)

  val imageCount: Int get() = blocks.count { it is PopopxProfileBlock.Image }
  val videoCount: Int get() = blocks.count { it is PopopxProfileBlock.Video }

  suspend fun load() {
    val draft = withContext(Dispatchers.IO) { store.loadEditable() }
    if (draft != null) {
      hadDraft = true
      profileId = draft.profileId
      title = draft.title
      subtitle = draft.subtitle.orEmpty()
      threshold = draft.unlockCredits?.takeIf { it > 0 }?.toString().orEmpty()
      sendMode = draft.sendMode
      ttlSeconds = if (draft.sendMode == PopopxProfileSendMode.EPHEMERAL) draft.ttlSeconds else 300
      antiSpy = draft.enableAntiSpyCamera
      blocks = draft.blocks
    }
    loading = false
  }

  fun thresholdValue(): Int? {
    val digits = threshold.filter { it in '0'..'9' }.take(PopopxProfileLimits.MAXIMUM_THRESHOLD_DIGITS)
    val value = digits.toIntOrNull() ?: return null
    if (value <= 0) return null
    return value.coerceAtMost(PopopxCommerceLimits.MAXIMUM_CREDITS_THRESHOLD)
  }

  fun assemble(): PopopxProfileManifest = PopopxProfileManifest(
    profileVersion = PopopxProfileLimits.VERSION,
    profileId = profileId,
    title = title,
    subtitle = subtitle.takeIf { it.isNotBlank() },
    sendMode = sendMode,
    ttlSeconds = if (sendMode == PopopxProfileSendMode.EPHEMERAL) ttlSeconds else 0,
    deliveryMode = PopopxProfileDelivery.FULL_MEDIA,
    omittedMediaCount = 0,
    enableAntiSpyCamera = antiSpy,
    unlockCredits = thresholdValue(),
    updatedAt = Clock.System.now().toEpochMilliseconds() / 1_000.0,
    blocks = blocks,
  )

  /** The manifest lands on disk only through here; a draft the wire would refuse is refused here too. */
  suspend fun save(): Boolean {
    errorText = null
    return try {
      withContext(Dispatchers.IO) { store.saveEditable(assemble()) }
      true
    } catch (e: PopopxProfileException) {
      errorText = e.error.reasonText()
      false
    } catch (e: Exception) {
      errorText = generalGetString(MR.strings.profile_builder_save_failed)
      false
    }
  }

  fun addTextBlock() {
    if (blocks.size >= PopopxProfileLimits.MAXIMUM_BLOCKS) return
    blocks = blocks + PopopxProfileBlock.Text("")
  }

  fun updateTextBlock(index: Int, text: String) {
    blocks = blocks.mapIndexed { i, block ->
      if (i == index && block is PopopxProfileBlock.Text) PopopxProfileBlock.Text(text) else block
    }
  }

  fun appendMedia(media: PopopxProfileMedia) {
    if (blocks.size >= PopopxProfileLimits.MAXIMUM_BLOCKS) {
      store.removeMedia(profileId, listOf(media.mediaId))
      errorText = PopopxProfileError.TooManyBlocks(blocks.size + 1).reasonText()
      return
    }
    blocks = blocks + when (media.kind) {
      PopopxProfileMediaKind.IMAGE -> PopopxProfileBlock.Image(media)
      PopopxProfileMediaKind.VIDEO -> PopopxProfileBlock.Video(media)
    }
  }

  fun removeBlock(index: Int) {
    val block = blocks.getOrNull(index) ?: return
    block.mediaItem?.let { store.removeMedia(profileId, listOf(it.mediaId)) }
    blocks = blocks.filterIndexed { i, _ -> i != index }
  }

  fun moveBlock(index: Int, delta: Int) {
    val target = index + delta
    if (index !in blocks.indices || target !in blocks.indices) return
    val mutable = blocks.toMutableList()
    val block = mutable.removeAt(index)
    mutable.add(target, block)
    blocks = mutable
  }

  suspend fun importPicked(uris: List<Uri>) {
    if (uris.isEmpty() || busy) return
    busy = true
    errorText = null
    var added: PopopxProfileMedia? = null
    try {
      for (uri in uris) {
        val source = withContext(Dispatchers.IO) { copyPickedToTmp(uri) } ?: continue
        try {
          val mime = runCatching {
            androidAppContext.contentResolver.getType(Uri.parse(uri.toString()))
          }.getOrNull()
          val media = withContext(Dispatchers.IO) {
            if (isVideoPick(mime, uri.toString())) {
              popopxProfileImportVideo(store, source, profileId)
            } else {
              popopxProfileImportImage(store, source, profileId)
            }
          }
          appendMedia(media)
          added = media
        } catch (e: PopopxProfileMediaException) {
          errorText = e.error.reasonText()
        } finally {
          source.delete()
        }
      }
    } finally {
      busy = false
    }
    val media = added ?: return
    showToast(
      String.format(
        generalGetString(MR.strings.profile_builder_media_added),
        generalGetString(
          if (media.kind == PopopxProfileMediaKind.IMAGE) MR.strings.profile_builder_kind_image
          else MR.strings.profile_builder_kind_video
        ),
        (media.bytes / 1024).toString() + " KB",
      )
    )
  }
}

@Composable
actual fun PopopxProfileBuilderScreen(close: () -> Unit) {
  val store = remember { PopopxProfileStore.shared }
  val model = remember { PopopxProfileBuilderModel(store) }
  val scope = rememberCoroutineScope()
  val mediaLauncher = rememberGetMultipleContentsLauncher { uris ->
    scope.launch { model.importPicked(uris) }
  }
  LaunchedEffect(Unit) { model.load() }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.me_profile_page))
    if (model.loading) {
      PopopxSection {
        Text(
          stringResource(MR.strings.profile_builder_loading),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary)
        )
      }
      SectionBottomSpacer()
      return@ColumnWithScrollBar
    }

    IdentitySection(model)
    PopopxDivider()
    PolicySection(model)
    PopopxDivider()
    ThresholdSection(model)
    PopopxDivider()
    BlocksSection(model) {
      try {
        mediaLauncher.launch("image/*;video/*")
      } catch (e: Exception) {
        model.errorText = generalGetString(MR.strings.profile_builder_media_unavailable)
      }
    }
    PopopxDivider()
    DeliverySection(model)

    PopopxSection {
      model.errorText?.let {
        Text(it, style = PopopxTypeScale.caption, color = MaterialTheme.colors.error)
        Spacer(Modifier.height(PopopxSpace.xs))
      }
      PopopxPrimaryButton(
        text = stringResource(MR.strings.profile_builder_save),
        icon = MR.images.ic_check,
        loading = model.busy,
        onClick = {
          scope.launch {
            if (model.save()) showToast(generalGetString(MR.strings.profile_builder_saved_toast))
          }
        },
      )
    }
    SectionBottomSpacer()
  }
}

@Composable
private fun IdentitySection(model: PopopxProfileBuilderModel) {
  val title = remember { mutableStateOf(TextFieldValue(model.title)) }
  val subtitle = remember { mutableStateOf(TextFieldValue(model.subtitle)) }
  PopopxSection(
    title = stringResource(MR.strings.profile_builder_identity),
    footnote = if (model.hadDraft) null else stringResource(MR.strings.profile_builder_no_draft),
  ) {
    ProfileFieldLabel(stringResource(MR.strings.profile_builder_title_label))
    ProfileTextField(
      state = title,
      placeholder = stringResource(MR.strings.profile_builder_title_prompt),
      onValueChange = {
        title.value = it
        model.title = it.text
      },
    )
    Text(
      String.format(
        generalGetString(MR.strings.profile_builder_title_count),
        popopxProfileGraphemeCount(title.value.text),
        PopopxProfileLimits.MAXIMUM_TITLE_CHARACTERS,
      ),
      style = PopopxTypeScale.caption,
      color = PopopxLabelHint,
      modifier = Modifier.padding(top = PopopxSpace.xxs),
    )
    Spacer(Modifier.height(PopopxSpace.s))
    ProfileFieldLabel(stringResource(MR.strings.profile_builder_subtitle_label))
    ProfileTextField(
      state = subtitle,
      placeholder = stringResource(MR.strings.profile_builder_subtitle_prompt),
      onValueChange = {
        subtitle.value = it
        model.subtitle = it.text
      },
    )
  }
}

@Composable
private fun PolicySection(model: PopopxProfileBuilderModel) {
  PopopxSection(title = stringResource(MR.strings.profile_builder_policy)) {
    Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      PopopxChip(
        text = stringResource(MR.strings.profile_card_label_ephemeral),
        selected = model.sendMode == PopopxProfileSendMode.EPHEMERAL,
        onClick = { model.sendMode = PopopxProfileSendMode.EPHEMERAL },
      )
      PopopxChip(
        text = stringResource(MR.strings.profile_card_label_standard),
        selected = model.sendMode == PopopxProfileSendMode.STANDARD,
        onClick = { model.sendMode = PopopxProfileSendMode.STANDARD },
      )
    }
    Text(
      stringResource(
        if (model.sendMode == PopopxProfileSendMode.EPHEMERAL) MR.strings.profile_builder_ephemeral_note
        else MR.strings.profile_builder_standard_note
      ),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xs),
    )
    if (model.sendMode == PopopxProfileSendMode.EPHEMERAL) {
      ProfileFieldLabel(
        stringResource(MR.strings.profile_builder_ttl_label),
        modifier = Modifier.padding(top = PopopxSpace.s),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
        for (option in PopopxProfileLimits.TTL_OPTIONS) {
          PopopxChip(
            text = popopxSecureDuration(option),
            selected = model.ttlSeconds == option,
            onClick = { model.ttlSeconds = option },
          )
        }
      }
    }
    PopopxToggleRow(
      title = stringResource(MR.strings.profile_builder_antispy),
      checked = model.antiSpy,
      onCheckedChange = { model.antiSpy = it },
      note = stringResource(MR.strings.profile_builder_antispy_note),
      icon = MR.images.ic_photo_camera,
      modifier = Modifier.padding(top = PopopxSpace.s),
    )
  }
}

@Composable
private fun ThresholdSection(model: PopopxProfileBuilderModel) {
  val threshold = remember { mutableStateOf(TextFieldValue(model.threshold)) }
  PopopxSection(title = stringResource(MR.strings.profile_builder_threshold_label)) {
    ProfileTextField(
      state = threshold,
      placeholder = stringResource(MR.strings.profile_builder_threshold_prompt),
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
      onValueChange = { value ->
        val digits = value.text.filter { it in '0'..'9' }.take(PopopxProfileLimits.MAXIMUM_THRESHOLD_DIGITS)
        threshold.value = TextFieldValue(digits, selection = TextFieldValue(digits).selection)
        model.threshold = digits
      },
    )
    Text(
      String.format(
        generalGetString(MR.strings.profile_builder_threshold_note),
        PopopxCommerceLimits.MAXIMUM_CREDITS_THRESHOLD,
      ),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xs),
    )
  }
}

@Composable
private fun BlocksSection(model: PopopxProfileBuilderModel, onAddMedia: () -> Unit) {
  PopopxSection(
    title = stringResource(MR.strings.profile_builder_blocks),
    footnote = String.format(
      generalGetString(MR.strings.profile_builder_blocks_count),
      model.blocks.size,
      PopopxProfileLimits.MAXIMUM_BLOCKS,
      model.imageCount,
      model.videoCount,
    ),
  ) {
    if (model.blocks.isEmpty()) {
      Text(
        stringResource(MR.strings.profile_builder_blocks_empty),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      Spacer(Modifier.height(PopopxSpace.xs))
    }
    model.blocks.forEachIndexed { index, block ->
      ProfileBlockRow(
        model = model,
        index = index,
        block = block,
        canMoveUp = index > 0,
        canMoveDown = index < model.blocks.size - 1,
      )
      if (index != model.blocks.lastIndex) Spacer(Modifier.height(PopopxSpace.xs))
    }
    Row(
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
      modifier = Modifier.padding(top = PopopxSpace.s),
    ) {
      PopopxChip(
        text = stringResource(MR.strings.profile_builder_add_text),
        selected = false,
        icon = MR.images.ic_edit,
        onClick = { if (!model.busy) model.addTextBlock() },
      )
      PopopxChip(
        text = stringResource(MR.strings.profile_builder_add_media),
        selected = false,
        icon = MR.images.ic_add_photo,
        onClick = { if (!model.busy) onAddMedia() },
      )
    }
    if (model.busy) {
      Text(
        stringResource(MR.strings.profile_builder_media_busy),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(top = PopopxSpace.xs),
      )
    }
  }
}

@Composable
private fun DeliverySection(model: PopopxProfileBuilderModel) {
  PopopxSection {
    Text(
      stringResource(MR.strings.profile_builder_mesh_note),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    val mediaBlocks = model.imageCount + model.videoCount
    Text(
      if (mediaBlocks > 0) String.format(generalGetString(MR.strings.profile_builder_delivery_media), mediaBlocks)
      else stringResource(MR.strings.profile_builder_delivery_text_only),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xs),
    )
  }
}

@Composable
private fun ProfileBlockRow(
  model: PopopxProfileBuilderModel,
  index: Int,
  block: PopopxProfileBlock,
  canMoveUp: Boolean,
  canMoveDown: Boolean,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusCard))
      .background(PopopxFieldSurface)
      .padding(PopopxSpace.s),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        String.format(
          generalGetString(
            when (block) {
              is PopopxProfileBlock.Text -> MR.strings.profile_builder_block_title_text
              is PopopxProfileBlock.Image -> MR.strings.profile_builder_block_title_image
              is PopopxProfileBlock.Video -> MR.strings.profile_builder_block_title_video
            }
          ),
          index + 1,
        ),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.weight(1f),
      )
      BlockActionIcon(MR.images.ic_arrow_upward, stringResource(MR.strings.profile_builder_move_up), canMoveUp) {
        model.moveBlock(index, -1)
      }
      BlockActionIcon(MR.images.ic_arrow_downward, stringResource(MR.strings.profile_builder_move_down), canMoveDown) {
        model.moveBlock(index, 1)
      }
      BlockActionIcon(MR.images.ic_delete, stringResource(MR.strings.profile_builder_remove_block), true) {
        model.removeBlock(index)
      }
    }
    when (block) {
      is PopopxProfileBlock.Text -> TextBlockField(
        text = block.text,
        placeholder = stringResource(MR.strings.profile_builder_text_prompt),
        onValueChange = { model.updateTextBlock(index, it) },
      )
      is PopopxProfileBlock.Image -> MediaRow(model.profileId, block.media)
      is PopopxProfileBlock.Video -> MediaRow(model.profileId, block.media)
    }
  }
}

@Composable
private fun BlockActionIcon(icon: ImageResource, description: String, enabled: Boolean, onClick: () -> Unit) {
  Box(
    Modifier
      .size(PopopxSize.hitTarget)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .clickable(enabled = enabled, onClick = onClick),
    contentAlignment = Alignment.Center,
  ) {
    Icon(
      painterResource(icon),
      contentDescription = description,
      tint = if (enabled) MaterialTheme.colors.onBackground
      else MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.disabled),
      modifier = Modifier.size(PopopxSize.iconM),
    )
  }
}

@Composable
private fun MediaRow(profileId: String, media: PopopxProfileMedia) {
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
    modifier = Modifier.padding(top = PopopxSpace.xs),
  ) {
    ProfileMediaThumbnail(profileId, media)
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Text(
        stringResource(
          if (media.kind == PopopxProfileMediaKind.IMAGE) MR.strings.profile_builder_kind_image
          else MR.strings.profile_builder_kind_video
        ),
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground,
      )
      Text(
        (media.bytes / 1024).toString() + " KB",
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
      )
    }
  }
}

@Composable
private fun ProfileMediaThumbnail(profileId: String, media: PopopxProfileMedia) {
  val uri = remember(profileId, media) {
    PopopxProfileStore.shared.mediaFile(profileId, media.mediaId, media.kind).toURI()
  }
  val bitmap by produceState<ImageBitmap?>(initialValue = null, uri) {
    value = withContext(Dispatchers.IO) {
      when (media.kind) {
        PopopxProfileMediaKind.IMAGE -> getBitmapFromUri(uri, withAlertOnException = false)
        PopopxProfileMediaKind.VIDEO ->
          getBitmapFromVideo(uri, timestamp = 0L, random = false, withAlertOnException = false).preview
      }
    }
  }
  Box(
    Modifier
      .size(96.dp)
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .background(PopopxSeparator),
    contentAlignment = Alignment.Center,
  ) {
    val preview = bitmap
    if (preview != null) {
      Image(
        preview,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Icon(
        painterResource(
          if (media.kind == PopopxProfileMediaKind.VIDEO) MR.images.ic_videocam else MR.images.ic_image
        ),
        contentDescription = null,
        tint = PopopxLabelHint,
        modifier = Modifier.size(PopopxSize.iconL),
      )
    }
  }
}

@Composable
private fun ProfileFieldLabel(text: String, modifier: Modifier = Modifier) {
  Text(
    text,
    style = PopopxTypeScale.caption,
    color = PopopxLabelHint,
    modifier = modifier.padding(bottom = PopopxSpace.xxs),
  )
}

@Composable
private fun ProfileTextField(
  state: MutableState<TextFieldValue>,
  placeholder: String,
  onValueChange: (TextFieldValue) -> Unit,
  keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Box(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 40.dp)
      .clip(shape)
      .background(PopopxFieldSurface)
      .border(PopopxSize.hairline, PopopxSeparator, shape)
      .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
    contentAlignment = Alignment.CenterStart,
  ) {
    DefaultBasicTextField(
      Modifier.fillMaxWidth(),
      state,
      placeholder = {
        Text(placeholder, style = PopopxTypeScale.body, color = PopopxLabelHint, maxLines = 1, overflow = TextOverflow.Ellipsis)
      },
      textStyle = PopopxTypeScale.body.copy(color = MaterialTheme.colors.onBackground),
      keyboardOptions = keyboardOptions,
      onValueChange = onValueChange,
    )
  }
}

@Composable
private fun TextBlockField(text: String, placeholder: String, onValueChange: (String) -> Unit) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Box(
    Modifier
      .fillMaxWidth()
      .padding(top = PopopxSpace.xs)
      .heightIn(min = 64.dp)
      .clip(shape)
      .background(MaterialTheme.colors.onBackground.copy(alpha = 0.04f))
      .border(PopopxSize.hairline, PopopxSeparator, shape)
      .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
  ) {
    BasicTextField(
      value = text,
      onValueChange = onValueChange,
      textStyle = PopopxTypeScale.body.copy(color = MaterialTheme.colors.onBackground),
      cursorBrush = SolidColor(PopopxBrand),
      modifier = Modifier.fillMaxWidth(),
      decorationBox = { inner ->
        Box {
          if (text.isEmpty()) {
            Text(placeholder, style = PopopxTypeScale.body, color = PopopxLabelHint)
          }
          inner()
        }
      },
    )
  }
}

private fun copyPickedToTmp(uri: Uri): File? = try {
  val input = androidAppContext.contentResolver.openInputStream(uri) ?: return null
  val file = File(tmpDir, "popopx-profile-pick-${commerceNewUuid()}.src")
  input.use { src -> file.outputStream().use { dst -> src.copyTo(dst) } }
  file
} catch (e: Exception) {
  null
}

private fun isVideoPick(mime: String?, uri: String): Boolean {
  if (mime != null) {
    if (mime.startsWith("video/")) return true
    if (mime.startsWith("image/")) return false
  }
  val path = uri.lowercase()
  return listOf(".mp4", ".mov", ".avi", ".mkv", ".webm", ".mpg", ".mpeg", ".3gp").any { path.endsWith(it) }
}
