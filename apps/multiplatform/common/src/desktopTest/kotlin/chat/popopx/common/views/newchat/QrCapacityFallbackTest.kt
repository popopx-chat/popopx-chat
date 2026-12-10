package chat.popopx.common.views.newchat

import boofcv.alg.fiducial.qrcode.QrCode
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// 2026-12-10: the entitlement sheet died in composition with `Packet too big` when a freshly minted
// voucher code outgrew every QR version. The encoder seam now answers null and the render falls back
// to a copy-the-text plate. These pin capacity facts through the real encoder, not arithmetic copies:
// byte mode at version 40 holds 2,953 bytes at level L and 2,331 at level M. Fixtures are lowercase
// on purpose — 'A' loops compress into alphanumeric mode, roughly doubling capacity, while the real
// codes (base64url + prefix) are byte-mode.

class QrCapacityFallbackTest {
  @Test
  fun ordinaryLinksStillRender() {
    assertNotNull(
      qrCodeBitmap(
        "https://smp1.example.invalid/a#lrdvu2d8A1GumSmoKb2krQmtKhWXq-tyGpHuM7aMwsw",
        256,
        QrCode.ErrorLevel.M,
      ),
    )
  }

  @Test
  fun anOversizePayloadReturnsNullInsteadOfThrowing() {
    assertNull(qrCodeBitmap("a".repeat(4000), 256, QrCode.ErrorLevel.L))
    assertNull(qrCodeBitmap("a".repeat(3000), 256, QrCode.ErrorLevel.L))
  }

  @Test
  fun theGuardFollowsTheEncoderNotACharCount() {
    // 2,500 bytes fits L (2,953) but not M (2,331): the same content must render at one level and
    // fall back at the other — the guard is the encoder, not a size heuristic that could drift.
    assertNotNull(qrCodeBitmap("a".repeat(2500), 256, QrCode.ErrorLevel.L))
    assertNull(qrCodeBitmap("a".repeat(2500), 256, QrCode.ErrorLevel.M))
  }
}
