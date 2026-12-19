package chat.popopx.common.views.chat

import chat.popopx.common.views.helpers.UploadContent
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import kotlin.math.min

/**
 * When the top-secret tier is armed, which landing point the draft takes. The table is read twice — by the
 * "+" panel cell that arms the tier and by the send key — so the refusal a user sees before arming and the
 * one enforced at send time cannot disagree (iOS `PopopxSecureRoute`, ComposeView.swift:28-131).
 *
 * The tier carries exactly two shapes: plain text (sealed by `PopopxSecurePayload`, biometrics to open) and
 * photos (the ordinary encrypted media pipeline with the secure duration as the burn timer; opening a photo
 * does **not** ask for biometrics, and `plus_panel_secure_image_note` says so). Everything else is refused by
 * kind, not by accident.
 */
sealed class PopopxSecureRoute {
  /** Plain text; a link preview is part of the text body, so this is still one sealed line. */
  object SecureText : PopopxSecureRoute()

  /** One or more photos: compression, metadata-free re-encode, encrypted attachment, burn timer = the tier's duration. */
  object SecureImage : PopopxSecureRoute()

  /** A draft this tier cannot carry, with the sentence the alert shows. */
  data class Refused(val refusal: PopopxSecureRouteRefusal) : PopopxSecureRoute()

  /**
   * The draft facts the table reads. A snapshot rather than a `ComposeState`: the table stays pure and
   * testable without a view, and the five flags are exactly the ones `attachmentDisabled` folds in.
   */
  data class Flags(
    val isEditing: Boolean = false,
    val isForwarding: Boolean = false,
    val isLive: Boolean = false,
    val isSending: Boolean = false,
    val isReporting: Boolean = false,
  ) {
    val isRewriting: Boolean get() = isEditing || isForwarding || isLive || isSending || isReporting

    /**
     * The send-time re-read of the table runs after the composer has already claimed `inProgress` for this
     * very send (the synchronous claim that stops a second tap). That claim is not a competing draft:
     * dropping exactly the one bit it set keeps the send from refusing itself, while the other four states
     * stay refused.
     */
    fun ignoringOwnSendClaim(own: Boolean): Flags = if (own) copy(isSending = false) else this
  }

  companion object {
    /** iOS `PopopxSecureCopy.defaultTTLSeconds`: the tier opens at one minute. */
    const val DEFAULT_TTL_SECONDS = 60

    fun route(preview: ComposePreview, secureTTL: Int?, flags: Flags): PopopxSecureRoute {
      if (secureTTL == null) return Refused(PopopxSecureRouteRefusal.NOT_ARMED)
      if (flags.isRewriting) return Refused(PopopxSecureRouteRefusal.DRAFT_IN_PROGRESS)
      return when (preview) {
        ComposePreview.NoPreview, is ComposePreview.CLinkPreview -> SecureText
        // A connection link goes out as its own `.chat` message; sealing it as text would break the invite.
        is ComposePreview.ChatLinkPreview -> Refused(PopopxSecureRouteRefusal.NOT_PLAIN_TEXT)
        is ComposePreview.MediaPreview ->
          if (preview.content.isEmpty()) SecureText
          else if (preview.content.all { isImage(it) }) SecureImage
          else Refused(PopopxSecureRouteRefusal.NOT_PLAIN_TEXT)
        is ComposePreview.VoicePreview, is ComposePreview.FilePreview ->
          Refused(PopopxSecureRouteRefusal.NOT_PLAIN_TEXT)
      }
    }

    /** The two `UploadContent` cases that become an `.image` message; a video cannot be promised a photo story. */
    fun isImage(content: UploadContent?): Boolean =
      content is UploadContent.SimpleImage || content is UploadContent.AnimatedImage

    /**
     * The one SMP TTL an armed-photo send carries. `smpTTL` is the message-level burn duration the user
     * picked, `secureTTL` is the top-secret dwell; with both armed the shorter one wins, so the photo never
     * outlives either promise. With only the secure tier armed the dwell alone is the burn timer.
     */
    fun imageTTLSeconds(smpTTL: Int?, secureTTL: Int): Int = smpTTL?.let { min(it, secureTTL) } ?: secureTTL
  }
}

/** Why the top-secret tier refused a draft. Split by the sentence the user needs, not by the code path. */
enum class PopopxSecureRouteRefusal { NOT_ARMED, DRAFT_IN_PROGRESS, NOT_PLAIN_TEXT }

/** `ComposeState` → `PopopxSecureRoute.Flags`: the five draft states the shared gate folds into `attachmentDisabled`, named once so the arming cell and the send path read the same five. */
fun ComposeState.popopxSecureFlags(): PopopxSecureRoute.Flags = PopopxSecureRoute.Flags(
  isEditing = editing,
  isForwarding = forwarding,
  isLive = liveMessage != null,
  isSending = inProgress,
  isReporting = reporting,
)

/**
 * The arming cell's read of the table, at the tier's default duration (iOS `popopxSecureRefusal`):
 * `route` with an armed TTL can only return `DRAFT_IN_PROGRESS` or `NOT_PLAIN_TEXT`, never `NOT_ARMED`.
 */
fun ComposeState.popopxSecureRefusal(defaultTTLSeconds: Int = PopopxSecureRoute.DEFAULT_TTL_SECONDS): PopopxSecureRouteRefusal? =
  (PopopxSecureRoute.route(preview, defaultTTLSeconds, popopxSecureFlags()) as? PopopxSecureRoute.Refused)?.refusal

/** The one sentence each refusal shows; shared by the arming cell's alert and the send-time alert. */
fun popopxSecureRefusalSentence(refusal: PopopxSecureRouteRefusal): String = when (refusal) {
  PopopxSecureRouteRefusal.NOT_ARMED -> generalGetString(MR.strings.secure_send_refused_not_armed)
  PopopxSecureRouteRefusal.DRAFT_IN_PROGRESS -> generalGetString(MR.strings.secure_send_refused_in_progress)
  PopopxSecureRouteRefusal.NOT_PLAIN_TEXT -> generalGetString(MR.strings.secure_send_refused_not_plain)
}
