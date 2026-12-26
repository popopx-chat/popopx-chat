package chat.popopx.common.ui.theme.liquidglass

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.ui.graphics.ShaderBrush

actual fun liquidGlassRealtimeSupported(): Boolean =
  Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

actual fun liquidGlassShaderSupported(): Boolean =
  Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

actual fun liquidGlassEdgeBrush(
  width: Float,
  height: Float,
  cornerRadius: Float,
  shine: Float,
  dispersion: Float,
  dark: Boolean,
): ShaderBrush? {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
  return runCatching { api33EdgeBrush(width, height, cornerRadius, shine, dispersion, dark) }.getOrNull()
}

private fun api33EdgeBrush(
  width: Float,
  height: Float,
  cornerRadius: Float,
  shine: Float,
  dispersion: Float,
  dark: Boolean,
): ShaderBrush {
  val shader = RuntimeShader(LIQUID_GLASS_EDGE_AGSL)
  shader.setFloatUniform("uSize", width, height)
  shader.setFloatUniform("uRadius", cornerRadius)
  shader.setFloatUniform("uShine", shine)
  shader.setFloatUniform("uDispersion", dispersion)
  shader.setFloatUniform("uDark", if (dark) 1f else 0f)
  return ShaderBrush(shader)
}

// Edge-only Microlens pass: a rounded-rect SDF identifies the rim band, the outward normal bends
// the specular highlight and shifts the R/B channels slightly (dispersion), and the top edge is
// lit more strongly than the flanks. Fill stays transparent so the blurred backdrop shows through.
private const val LIQUID_GLASS_EDGE_AGSL = """
uniform float2 uSize;
uniform float uRadius;
uniform float uShine;
uniform float uDispersion;
uniform float uDark;

half4 main(float2 fragCoord) {
    float2 halfSize = uSize * 0.5;
    float2 p = fragCoord - halfSize;
    float2 q = abs(p) - (halfSize - float2(uRadius));
    float dist = length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - uRadius;
    float band = 1.0 - smoothstep(0.0, 9.0, abs(dist + 3.0));
    float edge = 1.0 - smoothstep(0.0, 2.6, abs(dist + 1.0));
    float2 normal = normalize(p + float2(0.001, 0.001));
    float top = clamp(1.0 - fragCoord.y / max(uSize.y, 1.0), 0.0, 1.0);
    float refract = band * (0.30 + 0.70 * top);
    float shift = normal.x * uDispersion;
    float3 spec = float3(1.0 + shift * 0.28, 1.0 + shift * 0.05, 1.0 - shift * 0.28);
    float3 tint = mix(float3(1.0), float3(0.88, 0.90, 1.0), 0.16 * (1.0 - uDark));
    float3 color = spec * tint * (uShine * refract + uShine * 0.9 * edge);
    float alpha = clamp(edge * 0.58 + refract * 0.34, 0.0, 0.86);
    return half4(color * alpha, alpha);
}
"""
