package chat.popopx.common.media

import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

// Ported from `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Media/PopopxMediaStatus.swift`.
//
// The iOS header records why this type exists at all: the capsule once said "compressing & stripping
// metadata" and that sentence was false for three real paths (an animated GIF is passed through whole, a
// video may come back unchanged, a document is packed but not stripped). One status per attachment, decided
// by what the engine actually did, is the only claim the composer is allowed to make.
//
// The resolver is a line-for-line port, including its asymmetries: `compressed` alone does not decide;
// what kind the engine identified does. `REENCODED` means "this kind is always decoded and re-encoded on
// this platform even when the engine's size fuse declined the output" — on Android that is images, whose
// fallback (`saveImage`) re-encodes through the core.

enum class PopopxMediaStatus {
  /** The bytes sent were decoded and re-encoded with identity metadata (EXIF/GPS/time/device) discarded. */
  METADATA_REMOVED,

  /** Image path where the engine declined a size win but the platform re-encodes before sending anyway. */
  REENCODED,

  /** The engine shrank the payload without an identity-metadata claim (documents). */
  COMPRESSED,

  /** Bytes leave exactly as picked (animated images, passthrough, non-image fallbacks). */
  SENT_UNCHANGED,

  /** The large-group ceiling refused the attachment; it will not be sent from this preview. */
  BLOCKED;

  /**
   * Only these two imply "camera/location metadata is not in the sent bytes". The iOS badge distinguishes
   * them with different symbols but makes the same claim; nothing outside those two may be worded as a
   * privacy guarantee.
   */
  val impliesMetadataCleared: Boolean
    get() = this == METADATA_REMOVED || this == REENCODED

  /** Same label set as `PopopxMediaStatus.labelKey` on iOS. */
  fun label(): String = generalGetString(
    when (this) {
      METADATA_REMOVED -> MR.strings.media_status_metadata_removed
      REENCODED -> MR.strings.media_status_reencoded
      COMPRESSED -> MR.strings.media_status_compressed
      SENT_UNCHANGED -> MR.strings.media_status_sent_unchanged
      BLOCKED -> MR.strings.media_status_blocked
    }
  )

  companion object {
    /**
     * The one decision point, identical to the Swift `PopopxMediaStatus.resolve(blocked:compressed:kind:)`:
     * blocked first; then "the engine ran and actually shrank it" against the kind; then the image
     * fallback; everything else unchanged.
     */
    fun resolve(blocked: Boolean, compressed: Boolean, kind: PopopxAttachmentKind): PopopxMediaStatus {
      if (blocked) return BLOCKED
      if (compressed) {
        return when (kind) {
          PopopxAttachmentKind.IMAGE, PopopxAttachmentKind.VIDEO, PopopxAttachmentKind.PDF -> METADATA_REMOVED
          PopopxAttachmentKind.DOCUMENT -> COMPRESSED
          PopopxAttachmentKind.ANIMATED_IMAGE, PopopxAttachmentKind.PASSTHROUGH -> SENT_UNCHANGED
        }
      }
      return if (kind == PopopxAttachmentKind.IMAGE) REENCODED else SENT_UNCHANGED
    }
  }
}
