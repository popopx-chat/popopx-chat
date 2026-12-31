package chat.popopx.common.live

import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * Local, on-device beauty strengths in normalized `0.0f..1.0f`. Values are clamped at the boundary so the shader
 * uniform sync and persisted preferences can never feed out-of-range or non-finite values into OpenGL ES.
 */
class PopopxLiveBeautySettings private constructor(
  val smooth: Float,
  val whiten: Float,
  val rosy: Float,
) {
  val isActive: Boolean
    get() = smooth > 0.0f || whiten > 0.0f || rosy > 0.0f

  fun with(
    smooth: Float = this.smooth,
    whiten: Float = this.whiten,
    rosy: Float = this.rosy,
  ): PopopxLiveBeautySettings = of(smooth, whiten, rosy)

  override fun equals(other: Any?): Boolean =
    other is PopopxLiveBeautySettings && other.smooth == smooth && other.whiten == whiten && other.rosy == rosy

  override fun hashCode(): Int {
    var result = smooth.hashCode()
    result = 31 * result + whiten.hashCode()
    result = 31 * result + rosy.hashCode()
    return result
  }

  override fun toString(): String =
    "PopopxLiveBeautySettings(smooth=$smooth, whiten=$whiten, rosy=$rosy)"

  companion object {
    val OFF: PopopxLiveBeautySettings = PopopxLiveBeautySettings(0.0f, 0.0f, 0.0f)

    fun of(smooth: Float, whiten: Float, rosy: Float): PopopxLiveBeautySettings =
      PopopxLiveBeautySettings(clamp01(smooth), clamp01(whiten), clamp01(rosy))

    fun clamp01(value: Float): Float {
      if (value.isNaN()) return 0.0f
      val clamped = value.coerceIn(0.0f, 1.0f)
      return if (clamped == 0.0f) 0.0f else clamped
    }
  }
}

enum class PopopxLiveBeautyPreset(val settings: PopopxLiveBeautySettings) {
  OFF(PopopxLiveBeautySettings.OFF),
  NATURAL(PopopxLiveBeautySettings.of(0.35f, 0.25f, 0.15f)),
  REFINED(PopopxLiveBeautySettings.of(0.65f, 0.45f, 0.25f)),
  ROSY(PopopxLiveBeautySettings.of(0.50f, 0.35f, 0.60f)),
  ;

  companion object {
    private const val MATCH_EPSILON = 0.001f

    fun settingsFor(preset: PopopxLiveBeautyPreset): PopopxLiveBeautySettings = preset.settings

    fun forSettings(settings: PopopxLiveBeautySettings): PopopxLiveBeautyPreset? =
      entries.firstOrNull { preset ->
        abs(preset.settings.smooth - settings.smooth) <= MATCH_EPSILON &&
          abs(preset.settings.whiten - settings.whiten) <= MATCH_EPSILON &&
          abs(preset.settings.rosy - settings.rosy) <= MATCH_EPSILON
      }
  }
}

class PopopxLiveBeautyPreferences(private val defaults: Settings = settings) {
  fun read(): PopopxLiveBeautySettings = PopopxLiveBeautySettings.of(
    readUnit(KEY_SMOOTH),
    readUnit(KEY_WHITEN),
    readUnit(KEY_ROSY),
  )

  fun readPreset(): PopopxLiveBeautyPreset? {
    val raw = runCatching { defaults.getStringOrNull(KEY_PRESET) }.getOrNull() ?: return null
    return PopopxLiveBeautyPreset.entries.firstOrNull { it.name == raw }
  }

  fun write(settings: PopopxLiveBeautySettings, preset: PopopxLiveBeautyPreset? = PopopxLiveBeautyPreset.forSettings(settings)) {
    runCatching {
      defaults.putFloat(KEY_SMOOTH, settings.smooth)
      defaults.putFloat(KEY_WHITEN, settings.whiten)
      defaults.putFloat(KEY_ROSY, settings.rosy)
      if (preset != null) defaults.putString(KEY_PRESET, preset.name) else defaults.remove(KEY_PRESET)
    }
  }

  fun clear() {
    runCatching {
      defaults.remove(KEY_SMOOTH)
      defaults.remove(KEY_WHITEN)
      defaults.remove(KEY_ROSY)
      defaults.remove(KEY_PRESET)
    }
  }

  private fun readUnit(key: String): Float {
    val raw = runCatching { defaults.getFloat(key, 0.0f) }.getOrNull() ?: return 0.0f
    if (raw.isNaN()) return 0.0f
    val clamped = raw.coerceIn(0.0f, 1.0f)
    return if (clamped == 0.0f) 0.0f else clamped
  }

  companion object {
    const val KEY_SMOOTH: String = "chat.popopx.live.beauty.smooth"
    const val KEY_WHITEN: String = "chat.popopx.live.beauty.whiten"
    const val KEY_ROSY: String = "chat.popopx.live.beauty.rosy"
    const val KEY_PRESET: String = "chat.popopx.live.beauty.preset"
  }
}

data class PopopxLiveBeautyUniforms(
  val uSmooth: Float,
  val uWhiten: Float,
  val uRosy: Float,
) {
  val isIdentity: Boolean
    get() = uSmooth == 0.0f && uWhiten == 0.0f && uRosy == 0.0f

  companion object {
    fun from(settings: PopopxLiveBeautySettings): PopopxLiveBeautyUniforms = PopopxLiveBeautyUniforms(
      uSmooth = PopopxLiveBeautySettings.clamp01(settings.smooth),
      uWhiten = PopopxLiveBeautySettings.clamp01(settings.whiten),
      uRosy = PopopxLiveBeautySettings.clamp01(settings.rosy),
    )
  }
}

/** Thread-safe handoff from Compose/camera callbacks to the GL render thread. */
class PopopxLiveBeautyUniformSync(initial: PopopxLiveBeautySettings = PopopxLiveBeautySettings.OFF) {
  private val state = MutableStateFlow(PopopxLiveBeautyUniforms.from(initial))
  val uniforms: StateFlow<PopopxLiveBeautyUniforms> = state

  fun update(settings: PopopxLiveBeautySettings): Boolean {
    val next = PopopxLiveBeautyUniforms.from(settings)
    if (next == state.value) return false
    state.value = next
    return true
  }

  fun current(): PopopxLiveBeautyUniforms = state.value
}

object PopopxLiveBeautyShader {
  const val ATTRIB_POSITION: String = "aPosition"
  const val ATTRIB_TEX_COORD: String = "aTexCoord"
  const val UNIFORM_TEXTURE: String = "uTexture"
  const val UNIFORM_TEX_MATRIX: String = "uTexMatrix"
  const val UNIFORM_TEXEL_SIZE: String = "uTexelSize"
  const val UNIFORM_SMOOTH: String = "uSmooth"
  const val UNIFORM_WHITEN: String = "uWhiten"
  const val UNIFORM_ROSY: String = "uRosy"

  // Five-tap cross-filter with luminance-difference weights: flat skin averages strongly while high-contrast
  // eye/lip edges receive almost no weight, keeping facial detail intact without a face-detection pass.
  val VERTEX_SOURCE: String = """
    attribute vec4 aPosition;
    attribute vec2 aTexCoord;
    uniform mat4 uTexMatrix;
    varying vec2 vTexCoord;
    void main() {
      gl_Position = aPosition;
      vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
    }
  """.trimIndent()

  val FRAGMENT_SOURCE: String = """
    #extension GL_OES_EGL_image_external : require
    precision mediump float;
    varying vec2 vTexCoord;
    uniform samplerExternalOES uTexture;
    uniform vec2 uTexelSize;
    uniform float uSmooth;
    uniform float uWhiten;
    uniform float uRosy;

    float luma(vec3 color) {
      return dot(color, vec3(0.299, 0.587, 0.114));
    }

    void main() {
      vec3 center = texture2D(uTexture, vTexCoord).rgb;
      if (uSmooth + uWhiten + uRosy < 0.0001) {
        gl_FragColor = vec4(center, 1.0);
        return;
      }
      vec3 color = center;
      if (uSmooth > 0.0001) {
        vec2 stepUv = uTexelSize;
        vec3 up = texture2D(uTexture, vTexCoord + vec2(0.0, stepUv.y)).rgb;
        vec3 down = texture2D(uTexture, vTexCoord - vec2(0.0, stepUv.y)).rgb;
        vec3 left = texture2D(uTexture, vTexCoord - vec2(stepUv.x, 0.0)).rgb;
        vec3 right = texture2D(uTexture, vTexCoord + vec2(stepUv.x, 0.0)).rgb;
        float base = luma(center);
        float wUp = clamp(1.0 - abs(luma(up) - base) * 5.0, 0.0, 1.0);
        float wDown = clamp(1.0 - abs(luma(down) - base) * 5.0, 0.0, 1.0);
        float wLeft = clamp(1.0 - abs(luma(left) - base) * 5.0, 0.0, 1.0);
        float wRight = clamp(1.0 - abs(luma(right) - base) * 5.0, 0.0, 1.0);
        vec3 blurred = (center + up * wUp + down * wDown + left * wLeft + right * wRight) /
          (1.0 + wUp + wDown + wLeft + wRight);
        color = mix(center, blurred, uSmooth);
      }
      if (uWhiten > 0.0001) {
        vec3 lifted = color + (1.0 - color) * (uWhiten * 0.32);
        color = mix(color, lifted, 0.9);
      }
      if (uRosy > 0.0001) {
        color += vec3(0.075, 0.018, 0.035) * uRosy * (1.0 - color * 0.55);
      }
      gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
    }
  """.trimIndent()

  val COPY_FRAGMENT_SOURCE: String = """
    precision mediump float;
    varying vec2 vTexCoord;
    uniform sampler2D uTexture;
    void main() {
      gl_FragColor = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);
    }
  """.trimIndent()
}
