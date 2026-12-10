#version 460 core
#include <flutter/runtime_effect.glsl>

// Clean-room Orchestella Precision Optical Glass Shader (Impeller / SkSL).
// Original implementation based on rounded-box signed distance field (SDF),
// curved rim normal refraction, optional subtle dispersion, directional
// specular highlight, and adaptive readability tinting.

uniform vec2 uSize;        // Pane logical/pixel size
uniform vec4 uRect;        // Pane rect in backdrop texture coordinates (x, y, w, h)
uniform vec2 uTexSize;     // Backdrop texture dimensions
uniform float uRadius;     // Corner radius
uniform float uRefraction; // Edge refraction strength in pixels (0.0 for Light tier)
uniform float uDispersion; // Subtle RGB rim dispersion factor (0.0..1.0)
uniform float uFrost;      // Multi-tap soft frost radius in pixels
uniform float uIsDark;     // 1.0 dark/OLED, 0.0 light
uniform vec4 uTint;        // RGBA surface tint
uniform vec4 uRimColor;    // RGBA optical rim accent/specular tint

uniform sampler2D uBackdrop;

out vec4 fragColor;

float roundedBoxSdf(vec2 p, vec2 halfSize, float radius) {
  vec2 q = abs(p) - halfSize + vec2(radius);
  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - radius;
}

vec2 roundedBoxNormal(vec2 p, vec2 halfSize, float radius) {
  const float eps = 1.0;
  float dx = roundedBoxSdf(p + vec2(eps, 0.0), halfSize, radius) -
             roundedBoxSdf(p - vec2(eps, 0.0), halfSize, radius);
  float dy = roundedBoxSdf(p + vec2(0.0, eps), halfSize, radius) -
             roundedBoxSdf(p - vec2(0.0, eps), halfSize, radius);
  vec2 grad = vec2(dx, dy);
  float len = length(grad);
  return len > 0.0001 ? grad / len : vec2(0.0, -1.0);
}

vec3 sampleFrosted(vec2 uv, vec2 texel, float radiusPx) {
  if (radiusPx <= 0.25) {
    return texture(uBackdrop, clamp(uv, vec2(0.001), vec2(0.999))).rgb;
  }
  vec3 acc = texture(uBackdrop, clamp(uv, vec2(0.001), vec2(0.999))).rgb * 0.24;
  vec2 o1 = texel * radiusPx * 0.55;
  vec2 o2 = texel * radiusPx;
  acc += texture(uBackdrop, clamp(uv + vec2(o1.x, 0.0), vec2(0.001), vec2(0.999))).rgb * 0.11;
  acc += texture(uBackdrop, clamp(uv - vec2(o1.x, 0.0), vec2(0.001), vec2(0.999))).rgb * 0.11;
  acc += texture(uBackdrop, clamp(uv + vec2(0.0, o1.y), vec2(0.001), vec2(0.999))).rgb * 0.11;
  acc += texture(uBackdrop, clamp(uv - vec2(0.0, o1.y), vec2(0.001), vec2(0.999))).rgb * 0.11;
  acc += texture(uBackdrop, clamp(uv + vec2(o2.x, o2.y) * 0.707, vec2(0.001), vec2(0.999))).rgb * 0.08;
  acc += texture(uBackdrop, clamp(uv + vec2(-o2.x, o2.y) * 0.707, vec2(0.001), vec2(0.999))).rgb * 0.08;
  acc += texture(uBackdrop, clamp(uv + vec2(o2.x, -o2.y) * 0.707, vec2(0.001), vec2(0.999))).rgb * 0.08;
  acc += texture(uBackdrop, clamp(uv + vec2(-o2.x, -o2.y) * 0.707, vec2(0.001), vec2(0.999))).rgb * 0.08;
  return acc;
}

void main() {
  vec2 localPos = FlutterFragCoord().xy;
  vec2 safeSize = max(uSize, vec2(1.0));
  vec2 safeTex = max(uTexSize, vec2(1.0));
  vec2 halfSize = safeSize * 0.5;
  float r = clamp(uRadius, 1.0, min(halfSize.x, halfSize.y));

  vec2 centered = localPos - halfSize;
  float sdf = roundedBoxSdf(centered, halfSize, r);

  // Smooth anti-aliased edge mask (single return in main() for Windows impellerc safety)
  float alphaMask = 1.0 - smoothstep(-0.75, 0.75, sdf);

  float edgeDepth = clamp(-sdf, 0.0, 28.0);
  float rimBand = 1.0 - smoothstep(0.0, 14.0, edgeDepth);
  float innerBevel = 1.0 - smoothstep(0.0, 22.0, edgeDepth);

  vec2 normal = roundedBoxNormal(centered, halfSize, r);
  vec2 baseUv = (uRect.xy + (localPos / safeSize) * uRect.zw) / safeTex;
  vec2 texel = 1.0 / safeTex;

  // Curved optical rim bending profile (zero displacement in flat center)
  float bendProfile = innerBevel * innerBevel;
  vec2 refrOffset = -normal * (uRefraction * bendProfile) * texel;

  vec3 refracted;
  if (uDispersion > 0.01 && uRefraction > 0.1) {
    vec2 disp = refrOffset * (0.28 * uDispersion);
    float rr = sampleFrosted(baseUv + refrOffset + disp, texel, uFrost).r;
    float gg = sampleFrosted(baseUv + refrOffset, texel, uFrost).g;
    float bb = sampleFrosted(baseUv + refrOffset - disp, texel, uFrost).b;
    refracted = vec3(rr, gg, bb);
  } else {
    refracted = sampleFrosted(baseUv + refrOffset, texel, uFrost);
  }

  // Adaptive readability protection based on local sampled luminance
  float luma = dot(refracted, vec3(0.2126, 0.7152, 0.0722));
  float adaptiveOpacity = uTint.a;
  if (uIsDark > 0.5) {
    adaptiveOpacity = clamp(uTint.a + smoothstep(0.45, 0.90, luma) * 0.24, 0.0, 0.92);
  } else {
    adaptiveOpacity = clamp(uTint.a + smoothstep(0.55, 0.12, luma) * 0.22, 0.0, 0.92);
  }

  vec3 tinted = mix(refracted, uTint.rgb, adaptiveOpacity);

  // Directional top-left optical specular rim + subtle bottom counter-edge
  vec2 lightDir = normalize(vec2(-0.35, -0.94));
  float topSpecular = max(dot(normal, lightDir), 0.0);
  float rimHairline = (1.0 - smoothstep(0.0, 2.2, edgeDepth));
  float specularIntensity = rimHairline * (0.28 + 0.52 * topSpecular) + rimBand * 0.06 * topSpecular;

  vec3 finalRgb = mix(tinted, uRimColor.rgb, clamp(specularIntensity * uRimColor.a, 0.0, 0.85));

  // Subtle inner shadow contrast on light theme so glass never disappears against bright canvas
  if (uIsDark < 0.5) {
    float edgeStroke = (1.0 - smoothstep(0.0, 1.4, edgeDepth)) * (1.0 - topSpecular * 0.7);
    finalRgb = mix(finalRgb, vec3(0.08, 0.12, 0.18), edgeStroke * 0.18);
  }

  fragColor = vec4(finalRgb * alphaMask, alphaMask);
}
