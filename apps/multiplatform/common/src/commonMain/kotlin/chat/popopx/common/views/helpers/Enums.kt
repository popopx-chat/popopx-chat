@file:UseSerializers(UriSerializer::class)
package chat.popopx.common.views.helpers

import androidx.compose.runtime.saveable.Saver
import chat.popopx.common.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.*
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.net.URI

sealed class SharedContent {
  data class Text(val text: String): SharedContent()
  data class Media(val text: String, val uris: List<URI>): SharedContent()
  data class File(val text: String, val uri: URI): SharedContent()
  data class Forward(val chatItems: List<ChatItem>, val fromChatInfo: ChatInfo): SharedContent()
  data class ChatLink(val groupInfo: GroupInfo): SharedContent()
  object MyAddress: SharedContent()
}

enum class AnimatedViewState {
  VISIBLE, HIDING, GONE;
  fun isVisible(): Boolean {
    return this == VISIBLE
  }
  fun isHiding(): Boolean {
    return this == HIDING
  }
  fun isGone(): Boolean {
    return this == GONE
  }
  companion object {
    fun saver(): Saver<MutableStateFlow<AnimatedViewState>, *> = Saver(
      save = { it.value.toString() },
      restore = {
        MutableStateFlow(valueOf(it))
      }
    )
  }
}


@Serializer(forClass = URI::class)
object UriSerializer : KSerializer<URI> {
  override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("URI", PrimitiveKind.STRING)
  override fun serialize(encoder: Encoder, value: URI) = encoder.encodeString(value.toString())
  override fun deserialize(decoder: Decoder): URI = URI(decoder.decodeString())
}

@Serializable
sealed class UploadContent {
  @Serializable data class SimpleImage(val uri: URI, val fullImage: Boolean = false, val edited: Boolean = false): UploadContent()
  @Serializable data class AnimatedImage(val uri: URI, val fullImage: Boolean = false, val edited: Boolean = false): UploadContent()
  @Serializable data class Video(
    val uri: URI,
    val duration: Int,
    val fullImage: Boolean = false,
    val edited: Boolean = false,
    val isLooping: Boolean = true,
    val requiredPoints: Int = 0,
    val accessPolicy: String = if (requiredPoints > 0) "paid" else "public",
    val qualityPreset: String = "720p",
  ): UploadContent()
}

/** The picked attachment's content URI; every variant carries one. */
val UploadContent.uri: URI
  get() = when (this) {
    is UploadContent.SimpleImage -> uri
    is UploadContent.AnimatedImage -> uri
    is UploadContent.Video -> uri
  }

val UploadContent.isFullImage: Boolean
  get() = when (this) {
    is UploadContent.SimpleImage -> fullImage
    is UploadContent.AnimatedImage -> fullImage
    is UploadContent.Video -> fullImage
  }

val UploadContent.isEdited: Boolean
  get() = when (this) {
    is UploadContent.SimpleImage -> edited
    is UploadContent.AnimatedImage -> edited
    is UploadContent.Video -> edited
  }
