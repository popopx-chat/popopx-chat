package chat.popopx.desktop.devices

import boofcv.abst.fiducial.QrCodeDetector
import boofcv.factory.fiducial.ConfigQrCode
import boofcv.factory.fiducial.FactoryFiducial
import boofcv.io.image.ConvertBufferedImage
import boofcv.struct.image.GrayU8
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

// Reads the `popopx://pair?...` payload out of a device QR screenshot. BoofCV's precise detector
// works on grayscale; multi-code images yield the first payload that parses as a pairing link.

object PecsQrImage {
  fun decode(file: File): String? {
    val image = runCatching { ImageIO.read(file) }.getOrNull() ?: return null
    return decode(image)
  }

  fun decode(image: BufferedImage): String? {
    val gray = ConvertBufferedImage.convertFromSingle(image, null, GrayU8::class.java)
    val detector: QrCodeDetector<GrayU8> = FactoryFiducial.qrcode(ConfigQrCode(), GrayU8::class.java)
    detector.process(gray)
    val messages = detector.detections.mapNotNull { it.message?.takeIf(String::isNotBlank) }
    return messages.firstOrNull { it.startsWith("popopx://", ignoreCase = true) } ?: messages.firstOrNull()
  }
}
