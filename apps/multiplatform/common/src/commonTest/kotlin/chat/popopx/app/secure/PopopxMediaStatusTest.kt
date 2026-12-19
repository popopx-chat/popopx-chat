package com.popopxchat.popopx

import chat.popopx.common.media.PopopxAttachmentKind
import chat.popopx.common.media.PopopxMediaStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The composer's badge is a privacy claim: "metadata removed" may only appear when the engine really
// re-encoded that kind. These tests pin the whole resolve table of the iOS port, including the cases the
// old blanket sentence got wrong (animated passthrough, document compression, unchanged video).
class PopopxMediaStatusTest {

  @Test
  fun blockedWinsOverEverything() {
    for (kind in PopopxAttachmentKind.entries) {
      assertEquals(PopopxMediaStatus.BLOCKED, PopopxMediaStatus.resolve(blocked = true, compressed = true, kind = kind))
      assertEquals(PopopxMediaStatus.BLOCKED, PopopxMediaStatus.resolve(blocked = true, compressed = false, kind = kind))
    }
  }

  @Test
  fun compressedKindsClaimMetadataOnlyWhereItIsTrue() {
    for (kind in listOf(PopopxAttachmentKind.IMAGE, PopopxAttachmentKind.VIDEO, PopopxAttachmentKind.PDF)) {
      assertEquals(PopopxMediaStatus.METADATA_REMOVED, PopopxMediaStatus.resolve(blocked = false, compressed = true, kind = kind))
    }
    assertEquals(PopopxMediaStatus.COMPRESSED, PopopxMediaStatus.resolve(blocked = false, compressed = true, kind = PopopxAttachmentKind.DOCUMENT))
    assertEquals(PopopxMediaStatus.SENT_UNCHANGED, PopopxMediaStatus.resolve(blocked = false, compressed = true, kind = PopopxAttachmentKind.ANIMATED_IMAGE))
    assertEquals(PopopxMediaStatus.SENT_UNCHANGED, PopopxMediaStatus.resolve(blocked = false, compressed = true, kind = PopopxAttachmentKind.PASSTHROUGH))
  }

  @Test
  fun uncompressedImagesAreStillReencodedByThePlatform() {
    assertEquals(PopopxMediaStatus.REENCODED, PopopxMediaStatus.resolve(blocked = false, compressed = false, kind = PopopxAttachmentKind.IMAGE))
    for (kind in PopopxAttachmentKind.entries.filter { it != PopopxAttachmentKind.IMAGE }) {
      assertEquals(PopopxMediaStatus.SENT_UNCHANGED, PopopxMediaStatus.resolve(blocked = false, compressed = false, kind = kind))
    }
  }

  @Test
  fun onlyTwoStatusesImplyMetadataWasCleared() {
    assertTrue(PopopxMediaStatus.METADATA_REMOVED.impliesMetadataCleared)
    assertTrue(PopopxMediaStatus.REENCODED.impliesMetadataCleared)
    for (status in listOf(PopopxMediaStatus.COMPRESSED, PopopxMediaStatus.SENT_UNCHANGED, PopopxMediaStatus.BLOCKED)) {
      assertFalse(status.impliesMetadataCleared)
    }
  }
}
