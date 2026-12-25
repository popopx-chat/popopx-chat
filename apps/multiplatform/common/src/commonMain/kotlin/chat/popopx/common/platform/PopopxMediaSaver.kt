package chat.popopx.common.platform

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Saves [image] into the user's photo library. Returns true on success.
 * iOS parity: ProfileQRCodeSheet.saveToAlbum (writes the whole card image).
 */
expect fun savePopopxImageToPhotoLibrary(image: ImageBitmap): Boolean
