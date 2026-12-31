package chat.popopx.app.live

import chat.popopx.common.live.PopopxLiveBeautyPreferences
import chat.popopx.common.live.PopopxLiveBeautyPreset
import chat.popopx.common.live.PopopxLiveBeautySettings
import chat.popopx.common.live.PopopxLiveBeautyShader
import chat.popopx.common.live.PopopxLiveBeautyUniformSync
import chat.popopx.common.live.PopopxLiveBeautyUniforms
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxLiveBeautyTest {
  private fun newSettings(): PropertiesSettings = PropertiesSettings(Properties())

  @Test
  fun clamp01BoundsEveryInputIncludingNonFiniteValues() {
    assertEquals(0.0f, PopopxLiveBeautySettings.clamp01(-1.0f))
    assertEquals(0.0f, PopopxLiveBeautySettings.clamp01(-0.0001f))
    assertEquals(0.0f, PopopxLiveBeautySettings.clamp01(Float.NaN))
    assertEquals(0.0f, PopopxLiveBeautySettings.clamp01(Float.NEGATIVE_INFINITY))
    assertEquals(0.25f, PopopxLiveBeautySettings.clamp01(0.25f))
    assertEquals(1.0f, PopopxLiveBeautySettings.clamp01(1.0f))
    assertEquals(1.0f, PopopxLiveBeautySettings.clamp01(2.5f))
    assertEquals(1.0f, PopopxLiveBeautySettings.clamp01(Float.POSITIVE_INFINITY))
    assertFalse(PopopxLiveBeautySettings.clamp01(-0.0f).isNaN())
  }

  @Test
  fun settingsOfAndWithAlwaysStayInUnitRange() {
    val clamped = PopopxLiveBeautySettings.of(-3.0f, Float.NaN, 9.0f)
    assertEquals(0.0f, clamped.smooth)
    assertEquals(0.0f, clamped.whiten)
    assertEquals(1.0f, clamped.rosy)
    assertTrue(clamped.isActive)
    assertFalse(PopopxLiveBeautySettings.OFF.isActive)

    val base = PopopxLiveBeautyPreset.NATURAL.settings
    val onlyWhiten = base.with(smooth = 0.4f)
    assertEquals(0.4f, onlyWhiten.smooth)
    assertEquals(base.whiten, onlyWhiten.whiten)
    assertEquals(base.rosy, onlyWhiten.rosy)
    assertEquals(PopopxLiveBeautySettings.of(0.4f, base.whiten, base.rosy), onlyWhiten)
    assertEquals(base, PopopxLiveBeautySettings.of(base.smooth, base.whiten, base.rosy))
    assertEquals(base.hashCode(), PopopxLiveBeautySettings.of(base.smooth, base.whiten, base.rosy).hashCode())
    assertEquals(1.0f, base.with(smooth = 5.0f).smooth)
  }

  @Test
  fun presetsMapToStableDistinctSettingsAndMatchExactlyWithinEpsilon() {
    assertEquals(4, PopopxLiveBeautyPreset.entries.size)
    val distinct = PopopxLiveBeautyPreset.entries.map { it.settings }.toSet()
    assertEquals(4, distinct.size)
    assertEquals(PopopxLiveBeautySettings.OFF, PopopxLiveBeautyPreset.OFF.settings)
    for (preset in PopopxLiveBeautyPreset.entries) {
      assertEquals(preset.settings, PopopxLiveBeautyPreset.settingsFor(preset))
      assertEquals(preset, PopopxLiveBeautyPreset.forSettings(preset.settings))
    }
    assertEquals(PopopxLiveBeautyPreset.OFF, PopopxLiveBeautyPreset.forSettings(PopopxLiveBeautySettings.OFF))
    assertEquals(
      PopopxLiveBeautyPreset.REFINED,
      PopopxLiveBeautyPreset.forSettings(
        PopopxLiveBeautySettings.of(0.6505f, 0.4495f, 0.2504f),
      ),
    )
    assertNull(PopopxLiveBeautyPreset.forSettings(PopopxLiveBeautySettings.of(0.11f, 0.22f, 0.33f)))
    assertNull(PopopxLiveBeautyPreset.forSettings(PopopxLiveBeautySettings.OFF.with(rosy = 0.01f)))
  }

  @Test
  fun preferencesPersistHostSettingsAndPresetAcrossInstances() {
    val store = newSettings()
    val prefs = PopopxLiveBeautyPreferences(store)
    assertEquals(PopopxLiveBeautySettings.OFF, prefs.read())
    assertNull(prefs.readPreset())

    val refined = PopopxLiveBeautyPreset.REFINED.settings
    prefs.write(refined, PopopxLiveBeautyPreset.REFINED)
    val reloaded = PopopxLiveBeautyPreferences(store)
    assertEquals(refined, reloaded.read())
    assertEquals(PopopxLiveBeautyPreset.REFINED, reloaded.readPreset())
    assertEquals(PopopxLiveBeautyPreset.REFINED, PopopxLiveBeautyPreset.forSettings(reloaded.read()))

    val custom = PopopxLiveBeautySettings.of(0.42f, 0.31f, 0.27f)
    reloaded.write(custom)
    val customReload = PopopxLiveBeautyPreferences(store)
    assertEquals(custom, customReload.read())
    assertNull(customReload.readPreset())
    assertEquals(0.42f, store.getFloat(PopopxLiveBeautyPreferences.KEY_SMOOTH, -1f))
    assertEquals(0.31f, store.getFloat(PopopxLiveBeautyPreferences.KEY_WHITEN, -1f))
    assertEquals(0.27f, store.getFloat(PopopxLiveBeautyPreferences.KEY_ROSY, -1f))
    assertNull(store.getStringOrNull(PopopxLiveBeautyPreferences.KEY_PRESET))

    customReload.clear()
    val cleared = PopopxLiveBeautyPreferences(store)
    assertEquals(PopopxLiveBeautySettings.OFF, cleared.read())
    assertNull(cleared.readPreset())
  }

  @Test
  fun preferencesSanitizeCorruptOrOutOfRangeStoredValues() {
    val store = newSettings()
    val prefs = PopopxLiveBeautyPreferences(store)
    store.putFloat(PopopxLiveBeautyPreferences.KEY_SMOOTH, Float.NaN)
    store.putFloat(PopopxLiveBeautyPreferences.KEY_WHITEN, 7.5f)
    store.putFloat(PopopxLiveBeautyPreferences.KEY_ROSY, -2.0f)
    store.putString(PopopxLiveBeautyPreferences.KEY_PRESET, "NOT_A_PRESET")
    val sanitized = prefs.read()
    assertEquals(0.0f, sanitized.smooth)
    assertEquals(1.0f, sanitized.whiten)
    assertEquals(0.0f, sanitized.rosy)
    assertNull(prefs.readPreset())

    store.putString(PopopxLiveBeautyPreferences.KEY_PRESET, PopopxLiveBeautyPreset.ROSY.name)
    assertEquals(PopopxLiveBeautyPreset.ROSY, prefs.readPreset())
  }

  @Test
  fun uniformSyncTracksLatestClampedSettingsForGlThread() {
    val sync = PopopxLiveBeautyUniformSync()
    assertTrue(sync.current().isIdentity)
    assertEquals(PopopxLiveBeautyUniforms(0.0f, 0.0f, 0.0f), sync.uniforms.value)

    val natural = PopopxLiveBeautyPreset.NATURAL.settings
    assertTrue(sync.update(natural))
    assertEquals(PopopxLiveBeautyUniforms.from(natural), sync.current())
    assertEquals(natural.smooth, sync.current().uSmooth)
    assertEquals(natural.whiten, sync.current().uWhiten)
    assertEquals(natural.rosy, sync.current().uRosy)

    assertFalse(sync.update(PopopxLiveBeautySettings.of(natural.smooth, natural.whiten, natural.rosy)))
    assertTrue(sync.update(PopopxLiveBeautySettings.of(4.0f, -1.0f, Float.NaN)))
    assertEquals(PopopxLiveBeautyUniforms(1.0f, 0.0f, 0.0f), sync.current())
    assertEquals(1.0f, sync.uniforms.value.uSmooth)
    assertFalse(sync.current().isIdentity)
  }

  @Test
  fun shaderExposesEveryUniformUsedByTheBeautyProcessor() {
    val fragment = PopopxLiveBeautyShader.FRAGMENT_SOURCE
    val vertex = PopopxLiveBeautyShader.VERTEX_SOURCE
    assertTrue(fragment.contains("GL_OES_EGL_image_external"))
    assertTrue(fragment.contains("samplerExternalOES ${PopopxLiveBeautyShader.UNIFORM_TEXTURE}"))
    assertTrue(fragment.contains("uniform vec2 ${PopopxLiveBeautyShader.UNIFORM_TEXEL_SIZE}"))
    assertTrue(fragment.contains("uniform float ${PopopxLiveBeautyShader.UNIFORM_SMOOTH}"))
    assertTrue(fragment.contains("uniform float ${PopopxLiveBeautyShader.UNIFORM_WHITEN}"))
    assertTrue(fragment.contains("uniform float ${PopopxLiveBeautyShader.UNIFORM_ROSY}"))
    assertTrue(vertex.contains("attribute vec4 ${PopopxLiveBeautyShader.ATTRIB_POSITION}"))
    assertTrue(vertex.contains("attribute vec2 ${PopopxLiveBeautyShader.ATTRIB_TEX_COORD}"))
    assertTrue(vertex.contains("uniform mat4 ${PopopxLiveBeautyShader.UNIFORM_TEX_MATRIX}"))
    assertTrue(vertex.contains("gl_Position = ${PopopxLiveBeautyShader.ATTRIB_POSITION}"))
    assertNotNull(PopopxLiveBeautyShader.UNIFORM_SMOOTH)
    assertEquals(8, listOf(
      PopopxLiveBeautyShader.ATTRIB_POSITION,
      PopopxLiveBeautyShader.ATTRIB_TEX_COORD,
      PopopxLiveBeautyShader.UNIFORM_TEXTURE,
      PopopxLiveBeautyShader.UNIFORM_TEX_MATRIX,
      PopopxLiveBeautyShader.UNIFORM_TEXEL_SIZE,
      PopopxLiveBeautyShader.UNIFORM_SMOOTH,
      PopopxLiveBeautyShader.UNIFORM_WHITEN,
      PopopxLiveBeautyShader.UNIFORM_ROSY,
    ).toSet().size)
  }

  @Test
  fun copyShaderExposesTextureUniformForFboOutput() {
    val copy = PopopxLiveBeautyShader.COPY_FRAGMENT_SOURCE
    assertTrue(copy.contains("sampler2D ${PopopxLiveBeautyShader.UNIFORM_TEXTURE}"))
    assertTrue(PopopxLiveBeautyShader.FRAGMENT_SOURCE.contains("uniform samplerExternalOES ${PopopxLiveBeautyShader.UNIFORM_TEXTURE}"))
    assertFalse(copy.contains("samplerExternalOES"))
  }
}
