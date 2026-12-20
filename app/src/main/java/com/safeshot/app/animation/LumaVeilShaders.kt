package com.safeshot.app.animation

/**
 * Verbatim OpenGL ES 3.0 (#version 300 es) shaders extracted from Gemini's LumaVeil engine,
 * adapted only for Android Bitmap top-left Y orientation and full-screen dynamic aspect ratio.
 */
object LumaVeilShaders {

    const val QUAD_VERT = """#version 300 es
precision highp float;

layout(location = 0) in vec3 position;
layout(location = 1) in vec2 uv;

uniform vec4 u_uvSubRect;

out vec2 vUv;

void main() {
  vUv = u_uvSubRect.xy + uv * u_uvSubRect.zw;
  gl_Position = vec4(position, 1.0);
}
"""

    const val BLUR_LUMA_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 FragColor;

uniform sampler2D u_texture;
uniform vec2 u_direction;
uniform float u_blurRadius;
uniform vec2 u_resolution;
uniform int u_packPhotoLuma;
uniform float u_lumaGain;
uniform float u_photoAspect;
uniform vec2 u_lumaCenterGradient;

float centerLumaFieldBlur(vec2 photoUv) {
  vec2 d = (photoUv - 0.5) * 2.0;
  float aspect = max(0.05, u_photoAspect);
  // Keep gentle circularity on near-square/landscape frames while preventing tall portrait screens
  // (e.g. 1440x3120, aspect ~0.46) from squashing the center dome into the middle third.
  float mildAspect = clamp(aspect, 0.78, 1.28);
  if (mildAspect > 1.0) d.x *= mildAspect; else d.y /= mildAspect;
  float maxCorner = length(vec2(mildAspect > 1.0 ? mildAspect : 1.0, mildAspect > 1.0 ? 1.0 : (1.0 / mildAspect)));
  float radius = max(0.2, u_lumaCenterGradient.y);
  float r = length(d) / (radius * maxCorner);
  return 1.0 - smoothstep(0.0, 1.0, r);
}

float bakeCenterLumaGradient(float luma, vec2 photoUv) {
  float amount = clamp(u_lumaCenterGradient.x, 0.0, 1.0);
  if (amount <= 0.0005) return luma;
  float c = centerLumaFieldBlur(photoUv);
  float hiPull = smoothstep(0.65, 1.0, luma) * 0.38 * min(1.0, amount * 4.0);
  float baseLuma = clamp(luma - hiPull, 0.0, 1.0);
  return clamp(mix(baseLuma, c, amount), 0.0, 1.0);
}

void main() {
  vec4 outCol;
  if (u_blurRadius < 0.001) {
    outCol = texture(u_texture, vUv);
  } else {
    vec2 texel = (u_direction * max(0.5, u_blurRadius)) / max(vec2(1.0), u_resolution);
    float sigma = max(1.0, u_blurRadius * 0.5);
    float invTwoSigmaSq = 1.0 / (2.0 * sigma * sigma);

    vec4 sum = texture(u_texture, vUv);
    float totalWeight = 1.0;

    for (int p = 0; p < 4; p++) {
      float i0 = float(p * 2 + 1);
      float i1 = i0 + 1.0;
      float w0 = exp(-(i0 * i0) * invTwoSigmaSq);
      float w1 = exp(-(i1 * i1) * invTwoSigmaSq);
      float wPair = w0 + w1;
      float off = (i0 * w0 + i1 * w1) / wPair;
      vec2 stepUv = texel * (off * 0.5);
      sum += (
        texture(u_texture, clamp(vUv + stepUv, 0.0, 1.0)) +
        texture(u_texture, clamp(vUv - stepUv, 0.0, 1.0))
      ) * wPair;
      totalWeight += 2.0 * wPair;
    }
    outCol = sum / max(0.00001, totalWeight);
  }

  if (u_packPhotoLuma == 1) {
    float rawLuma = clamp(dot(outCol.rgb, vec3(0.299, 0.587, 0.114)) * u_lumaGain, 0.0, 1.0);
    outCol.a = bakeCenterLumaGradient(rawLuma, vUv);
  }

  FragColor = outCol;
}
"""

    const val REVEAL_1D_LUT_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 FragColor;

uniform int u_isLightCard;
uniform float u_revealProgress;
uniform float u_sweepEasing;
uniform float u_scanBandWidth;
uniform float u_scanBandFeather;

float evalWhiteVeilScanPos(float revP) {
  float p = clamp(revP, 0.0, 1.0);
  float easeExp = clamp(u_sweepEasing, 0.25, 3.0) / 0.85;
  float ps = pow(p, easeExp);
  float curved = mix(ps, 1.0 - pow(1.0 - ps, 1.75), 0.45);
  return mix(0.88, -0.10, curved);
}

void main() {
  float bl = clamp(vUv.x, 0.0, 1.0);
  float progress = clamp(u_revealProgress, 0.0, 1.0);
  float scanPos = evalWhiteVeilScanPos(progress);

  float ringWidth = max(0.025, u_scanBandWidth * 1.28) * (1.0 - 0.20 * smoothstep(0.42, 0.96, progress));
  float delta = bl - scanPos;
  float wakeMul = mix(1.65, 1.12, smoothstep(0.35, 0.92, progress));
  float sideWidth = (delta >= 0.0) ? (ringWidth * wakeMul) : (ringWidth * 0.95);
  float envelope = smoothstep(0.005, 0.14, progress) * (1.0 - smoothstep(0.72, 0.99, progress));
  float fBand = clamp(u_scanBandFeather, 0.0, 1.0);
  float dNorm = abs(delta) / max(0.001, sideWidth);

  float crispBand = pow(1.0 - smoothstep(0.0, 1.0, dNorm), 1.18);
  float gaussSigma = 0.52 + 1.05 * fBand;
  float softBell = exp(-0.5 * (dNorm / gaussSigma) * (dNorm / gaussSigma));
  float wideSkirt = exp(-0.5 * pow(dNorm / (1.15 + 2.0 * fBand), 2.0)) * (0.45 * fBand);
  float featheredBand = clamp(max(softBell, wideSkirt), 0.0, 1.0);
  float procLuma = clamp(mix(crispBand, featheredBand, fBand) * envelope, 0.0, 1.0);

  float veilOpacity = 1.0 - smoothstep(0.24, 0.98, progress);
  float vfm = 1.0 + 1.15 * fBand;
  float spatialVeil = 1.0 - smoothstep(scanPos - 0.18 * vfm, scanPos + 0.14 * vfm, bl);
  float coreMist = 0.50 * (1.0 - smoothstep(scanPos - 0.10 * vfm, scanPos + 0.07 * vfm, bl)) * (1.0 - smoothstep(0.58, 0.98, progress));
  float veil = clamp(max(spatialVeil * veilOpacity, coreMist), 0.0, 1.0);
  veil = mix(1.0, veil, smoothstep(0.0, 0.10, progress)) * (1.0 - smoothstep(0.86, 0.995, progress));

  float crestShadowLift = (u_isLightCard != 0)
    ? (0.020 * pow(procLuma, 2.4))
    : (0.072 * pow(procLuma, 1.85));

  FragColor = vec4(procLuma, veil, crestShadowLift, 0.0);
}
"""

    const val FIELD_LUT_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 FragColor;

uniform float u_particleLumaSmoothMin;
uniform float u_particleLumaSmoothMax;

uniform sampler2D u_lumaImageTexture;
uniform sampler2D u_reveal1DLut;
uniform float u_squareAspect;
uniform float u_photoAspect;

uniform int uEvalVeil;
uniform int uLiveWaveCount;
uniform float uTime;
uniform vec2 uCanvasRes;
uniform float uSquareSize;
uniform float uCornerRadius;
uniform float uBoxCenterYOffset;
uniform vec4 uVeilShape;
uniform float uVeilEdge;

uniform vec4 uWaveDirs[3];
uniform vec4 uWavePreA[3];
uniform vec4 uWavePreB[3];
uniform vec4 uWavePreC[3];
uniform float uWaveOctaves[3];

uniform vec2 u_noiseFieldHalfSpan;
uniform float u_dispForce;
uniform float u_uvSpace;
uniform float u_turbSmoothMax;
uniform vec2 u_accumulatedTurbulence;
uniform float u_visibleWaveAffect;
uniform float u_visibleWaveFrequency;
uniform float u_noise3DContrast;
uniform vec3 u_visibleWaveDirection;

const float MODE_PHASE_PER_Q = 1.2987;
const mat3 m3Trig = mat3(
   0.00,  0.80,  0.60,
  -0.80,  0.36, -0.48,
  -0.60, -0.48,  0.64
);

float sdRoundedBox(vec2 p, vec2 b, float r) {
  vec2 q = abs(p) - b + r;
  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

vec2 hash22(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
  p3 += dot(p3, p3.yzx + 33.33);
  vec2 h = fract((p3.xx + p3.yz) * p3.zy);
  float angle = h.x * 6.28318530718;
  return vec2(cos(angle), sin(angle));
}

float gradNoise(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
  float a = dot(hash22(i + vec2(0.0, 0.0)), f - vec2(0.0, 0.0));
  float b = dot(hash22(i + vec2(1.0, 0.0)), f - vec2(1.0, 0.0));
  float c = dot(hash22(i + vec2(0.0, 1.0)), f - vec2(0.0, 1.0));
  float d = dot(hash22(i + vec2(1.0, 1.0)), f - vec2(1.0, 1.0));
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float smoothWaveFbm(vec2 p, float octaves) {
  float sum = 0.0;
  float weightSum = 0.0;
  float amp = 1.0;
  mat2 rot = mat2(0.8, -0.6, 0.6, 0.8);
  for (int oct = 0; oct < 4; oct++) {
    float w = clamp(octaves - float(oct), 0.0, 1.0);
    if (w <= 0.0001) break;
    sum += (amp * w) * gradNoise(p);
    weightSum += amp * w;
    p = rot * p * 2.02 + vec2(3.1, 1.7);
    amp *= 0.48;
  }
  return (weightSum > 0.0001) ? (sum / weightSum) * 1.45 : 0.0;
}

float veilFbm(vec2 p) {
  float n = 0.58 * (gradNoise(p) * 0.5 + 0.5);
  p = p * 2.07 + vec2(17.1, 31.7);
  n += (0.58 * 0.42) * (gradNoise(p) * 0.5 + 0.5);
  return n;
}

float evalSmoothedVeilShade(vec2 uv) {
  if (uEvalVeil == 0 || uLiveWaveCount <= 0) return 0.0;
  vec2 canvasRes = max(vec2(1.0), uCanvasRes);
  vec2 boxLocal = (uv - 0.5) * canvasRes + vec2(0.0, uBoxCenterYOffset);
  vec2 p = vec2(boxLocal.x, -boxLocal.y);

  float halfW = max(uSquareSize * 0.5, 2.0);
  float halfH = max(halfW / max(u_squareAspect, 0.05), 2.0);
  vec2 halfBox = vec2(halfW, halfH);
  float minHalf = min(halfW, halfH);
  float radius = clamp(uCornerRadius, 0.0, minHalf);
  float dNorm = sdRoundedBox(p, halfBox, radius) / minHalf;
  if (dNorm > 0.12) return 0.0;

  vec2 q = p / halfBox;
  float wander = clamp(uVeilShape.z, 0.0, 1.0);
  float driftT = uTime * max(0.0, uVeilShape.w);

  float accum = 0.0;
  float totalW = 0.0;
  for (int idx = 0; idx < 3; idx++) {
    if (idx >= uLiveWaveCount) break;

    float origIdx = floor(uWaveOctaves[idx] / 16.0);
    float turbOctaves = uWaveOctaves[idx] - origIdx * 16.0;

    vec2 warp = vec2(0.0);
    vec2 qWarped = q;
    float dNormWarped = dNorm;
    if (wander > 0.0001) {
      vec2 wPos = q * 1.12 + vec2(driftT * 0.42, -driftT * 0.34) + origIdx * vec2(3.7, 5.3);
      warp = vec2(veilFbm(wPos + vec2(1.7, 3.1)), veilFbm(wPos + vec2(8.3, 4.9))) - 0.5;
      qWarped = q + warp * (wander * 0.46);
      dNormWarped = sdRoundedBox(qWarped * halfBox, halfBox, radius) / minHalf;
    }

    vec2 qEval = qWarped;
    float dIn = max(0.0, -dNormWarped);
    float turb = uWavePreC[idx].z;
    if (turb > 0.0005) {
      float drift = uWavePreA[idx].z;
      float turbScale = uWavePreC[idx].w;
      vec2 nCoord = qWarped * turbScale + vec2(drift, -drift * 0.78) + vec2(origIdx * 4.7, origIdx * 2.9);
      vec2 tw = vec2(smoothWaveFbm(nCoord, turbOctaves), smoothWaveFbm(nCoord + vec2(5.2, 1.3), turbOctaves));
      qEval = qWarped + tw * (turb * 0.36);
      float dWarped = sdRoundedBox(qEval * halfBox, halfBox, radius) / minHalf;
      dIn = max(0.0, -dWarped);
    }

    float invEdgeW = uWavePreB[idx].x;
    float edgePower = uWavePreB[idx].y;
    float ef = exp(-pow(dIn * invEdgeW, edgePower));
    float ex = exp(-pow(max(0.0, 1.0 - abs(qEval.x)) * invEdgeW, edgePower));
    float ey = exp(-pow(max(0.0, 1.0 - abs(qEval.y)) * invEdgeW, edgePower));
    float edgeField = ef + uWavePreB[idx].z * ex * ey;

    float uProj = dot(qEval, uWaveDirs[idx].xy);
    float asymProj = dot(qEval, uWaveDirs[idx].zw);
    float asymWeight = clamp(1.0 + uWavePreB[idx].w * asymProj, 0.0, 2.5);
    float phiSec = (1.9082 + 1.2987 * uProj) - edgeField * uWavePreA[idx].w * asymWeight;

    float dtWave = uWavePreA[idx].x - phiSec;
    float lateral = (dtWave / MODE_PHASE_PER_Q) + (warp.x - warp.y * 0.62) * wander * 0.52;
    float latSq = lateral * lateral;

    float coreCloud = exp(latSq * uWavePreC[idx].x);
    float wideFold = exp(latSq * uWavePreC[idx].y) * 0.20;
    float band = clamp(coreCloud * 0.88 + wideFold, 0.0, 1.0);

    float cornerHug = smoothstep(-0.32, 0.02, dNorm) * uVeilEdge * 0.38 * smoothstep(0.08, 0.68, band);
    float shade = clamp(band * 0.90 + cornerHug, 0.0, 1.0);
    float w = uWavePreA[idx].y;
    accum += shade * w;
    totalW += w;
  }

  return (totalW > 0.001) ? clamp(accum / max(1.0, totalW * 0.86), 0.0, 1.0) : 0.0;
}

float fbm3DField(vec3 p) {
  vec3 q = p;
  q += 0.35 * sin(q.yzx * 1.4 + vec3(0.0, 2.1, 4.2));
  q += 0.25 * cos(q.zxy * 2.3 + vec3(1.5, 3.7, 0.8));
  float val = 0.0;
  float amp = 0.5;
  vec3 dir1 = vec3(0.81, 0.43, -0.39);
  vec3 dir2 = vec3(-0.42, 0.77, 0.48);
  vec3 dir3 = vec3(0.41, -0.47, 0.78);
  for (int i = 0; i < 4; i++) {
    float d1 = dot(q, dir1);
    float d2 = dot(q, dir2);
    float d3 = dot(q, dir3);
    float wave = sin(d1) * cos(d2) + sin(d2) * cos(d3) + sin(d3) * cos(d1);
    wave += 0.3 * sin(d1 * 1.3 - d2 * 1.7 + d3 * 1.1);
    val += amp * wave;
    q = m3Trig * q * 1.97 + vec3(1.71, 2.93, 4.17);
    q += 0.15 * sin(q.yzx * 1.8);
    amp *= 0.5;
  }
  return val * 0.55;
}

vec2 turbulenceNoise2DField(vec2 p) {
  vec3 p1 = vec3(p.x * 3.6 + 12.34, p.y * 4.0 + 56.78, (p.x + p.y) * 2.4 + 91.23);
  const vec3 sinK = vec3(-0.76960588, 0.20385969, 0.95559414);
  const vec3 cosK = vec3(0.63851921, -0.97900012, -0.29468600);
  vec3 s1 = sin(p1);
  vec3 c1 = cos(p1);
  vec3 s2 = s1 * cosK + c1 * sinK;
  vec3 c2 = c1 * cosK - s1 * sinK;
  vec2 val = vec2(dot(s1, vec3(1.0)), dot(s2, vec3(1.0)));

  vec3 s1_2 = 2.0 * s1 * c1;
  vec3 s2_2 = 2.0 * s2 * c2;
  val += 0.5 * vec2(dot(s1_2, vec3(1.0)), dot(s2_2, vec3(1.0)));

  vec3 c1_2 = 1.0 - 2.0 * s1 * s1;
  vec3 c2_2 = 1.0 - 2.0 * s2 * s2;
  vec3 s1_4 = 2.0 * s1_2 * c1_2;
  vec3 s2_4 = 2.0 * s2_2 * c2_2;
  val += 0.25 * vec2(dot(s1_4, vec3(1.0)), dot(s2_4, vec3(1.0)));
  return val * 0.57142857;
}

float loaderDotMatte(float veilShade) {
  float lumaAtDot = clamp(veilShade * 1.55, 0.0, 1.0);
  float lMin = u_particleLumaSmoothMin;
  float lMax = max(lMin + 0.01, u_particleLumaSmoothMax);
  return smoothstep(lMin, lMax, lumaAtDot);
}

float revealRingLumaAtStageUv(vec2 stageUv) {
  vec2 stageRes = max(vec2(1.0), uCanvasRes);
  float mHalf = max(uSquareSize * 0.5, 2.0);
  vec2 mHalfBox = vec2(mHalf, max(mHalf / max(u_squareAspect, 0.05), 2.0));
  vec2 mBoxSize = max(mHalfBox * 2.0, vec2(4.0));
  vec2 mBoxLocal = (stageUv - 0.5) * stageRes + vec2(0.0, uBoxCenterYOffset);
  vec2 mBoxUv = mBoxLocal / mBoxSize + 0.5;
  float mBoxAspect = mBoxSize.x / max(1.0, mBoxSize.y);
  float mImgAspect = max(0.001, u_photoAspect);
  vec2 mImgUv = mBoxUv;
  if (mBoxAspect > mImgAspect) {
    mImgUv.y = (mBoxUv.y - 0.5) / (mBoxAspect / mImgAspect) + 0.5;
  } else {
    mImgUv.x = (mBoxUv.x - 0.5) / (mImgAspect / mBoxAspect) + 0.5;
  }
  // Flip Y to match Android Bitmap top-row-first GLUtils.texImage2D upload
  mImgUv.y = 1.0 - mImgUv.y;
  float baseLuma = textureLod(u_lumaImageTexture, clamp(mImgUv, 0.0, 1.0), 0.0).a;
  return textureLod(u_reveal1DLut, vec2(baseLuma, 0.5), 0.0).x;
}

void main() {
  vec2 halfSpan = max(vec2(1.0), u_noiseFieldHalfSpan);
  vec2 latticeP = (vUv - 0.5) * 2.0 * halfSpan;

  vec2 noiseDisp = vec2(0.0);
  if (u_dispForce > 0.0001) {
    float uvMultiplier = max(0.0001, u_uvSpace * 5.0);
    vec2 raw2D = turbulenceNoise2DField(latticeP * uvMultiplier + u_accumulatedTurbulence);
    vec2 norm2D = clamp(raw2D * 0.5 + 0.5, 0.0, 1.0);
    vec2 sm2D = smoothstep(0.0, max(0.001, u_turbSmoothMax), norm2D);
    noiseDisp = (sm2D * 2.0 - 1.0) * (u_dispForce * 0.5);
  }

  if (uEvalVeil != 0) {
    float veilShade = evalSmoothedVeilShade(vUv);
    FragColor = vec4(noiseDisp, loaderDotMatte(veilShade), veilShade);
    return;
  }

  float noiseMod = 1.0;
  float noiseFactor = clamp(u_visibleWaveAffect, 0.0, 2.0);
  if (noiseFactor > 0.0001) {
    float waveFreq = u_visibleWaveFrequency * 100.0;
    vec3 samplePos3D = vec3((latticeP + noiseDisp) * waveFreq, 0.0) + u_visibleWaveDirection;
    float nVal = fbm3DField(samplePos3D);
    float norm3D = clamp(nVal * 0.5 + 0.5, 0.0, 1.0);
    float sm3D = smoothstep(0.0, 1.0, norm3D);
    float pow3D = pow(sm3D, max(0.01, u_noise3DContrast));
    float scaleMin = max(0.0, 1.0 - 0.85 * noiseFactor);
    float scaleMax = 1.0 + 0.85 * noiseFactor;
    noiseMod = mix(1.0, mix(scaleMin, scaleMax, pow3D), min(1.0, noiseFactor));
  }

  FragColor = vec4(noiseDisp, noiseMod, revealRingLumaAtStageUv(vUv));
}
"""

    fun buildCompositeFrag(specPhase: Int, specClusterSplit: Int): String {
        return """#version 300 es
#define SPEC_PHASE $specPhase
#define SPEC_CLUSTER_SPLIT $specClusterSplit
precision highp float;

in vec2 vUv;
out vec4 FragColor;

uniform int u_phase;
uniform vec2 u_fragCoordOffset;
uniform float u_canvasWidth;
uniform float u_canvasHeight;
uniform float u_squareSize;
uniform float u_squareAspect;
uniform float u_cornerRadius;
uniform float u_edgeFeatherSoftness;
uniform float u_boxCenterYOffset;
uniform vec3 u_bgColor;
uniform vec3 u_insideBaseColor;
uniform float u_loaderGain;
uniform float u_entryMix;

uniform float u_veilDepth;
uniform vec3 u_veilTint;
uniform float u_grainStrength;
uniform vec4 u_filmGrainA;
uniform vec3 u_filmGrainB;
uniform float u_timer;

uniform sampler2D u_fieldLutTexture;
uniform sampler2D u_lumaImageTexture;
uniform sampler2D u_photoTexture;
uniform sampler2D u_reveal1DLut;
uniform sampler2D u_rawPhotoTexture;
uniform vec3 u_dotMatteCurve;
uniform vec2 u_noiseFieldHalfSpan;

uniform float u_photoAspect;
uniform float u_revealProgress;
uniform float u_lumaWarp;
uniform float u_lumaGain;
uniform float u_gradientOpacity;
uniform float u_dodgeBurn;

uniform float u_particlesVisibility;
uniform float u_dotSize;
uniform float u_dotSpacing;
uniform float u_edgeRadius;
uniform float u_rotationAngle;
uniform float u_dispForce;
uniform float u_visibleWaveAffect;
uniform vec3 u_particleColor;
uniform float u_particleBoost;
uniform float u_loaderRgbShift;
uniform float u_loaderRgbAngle;
uniform float u_loaderRgbOpacity;
uniform vec3 u_loaderRgbColorA;
uniform vec3 u_loaderRgbColorB;
uniform vec3 u_loaderRgbColorC;

float posMod(float x, float m) {
  return x - m * floor(x / m);
}

float sdRoundedBox(vec2 p, vec2 b, float r) {
  vec2 q = abs(p) - b + r;
  return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

vec2 getMediaUv(vec2 uvCoord, float viewAspect, float mediaAspect) {
  float imgAspect = max(0.001, mediaAspect);
  vec2 imgUv = uvCoord;
  if (viewAspect > imgAspect) {
    float scaleY = viewAspect / imgAspect;
    imgUv.y = (uvCoord.y - 0.5) / scaleY + 0.5;
  } else {
    float scaleX = imgAspect / viewAspect;
    imgUv.x = (uvCoord.x - 0.5) / scaleX + 0.5;
  }
  imgUv.y = 1.0 - imgUv.y;
  return clamp(imgUv, 0.0, 1.0);
}

vec2 getBoxPhotoUv(vec2 screenUv, vec2 canvasRes, vec2 halfBox, float mediaAspect) {
  vec2 boxSize = max(halfBox * 2.0, vec2(4.0));
  vec2 boxLocal = (screenUv - 0.5) * canvasRes + vec2(0.0, u_boxCenterYOffset);
  vec2 stageUv = boxLocal / boxSize + 0.5;
  float boxAspect = boxSize.x / max(1.0, boxSize.y);
  return getMediaUv(stageUv, boxAspect, mediaAspect);
}

#if SPEC_PHASE != 1
float filmGrainSoftLight(float base, float blend) {
  return (blend < 0.5)
    ? (base - (1.0 - 2.0 * blend) * base * (1.0 - base))
    : (base + (2.0 * blend - 1.0) * (sqrt(max(base, 0.0)) - base));
}

float filmGrainHash12(vec2 p, float seed) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031 + seed * vec3(0.0713, 0.1137, 0.1731));
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}

float filmGrainValueNoise(vec2 p, float seed) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  vec2 u = f * f * (3.0 - 2.0 * f);
  float a = filmGrainHash12(i, seed);
  float b = filmGrainHash12(i + vec2(1.0, 0.0), seed);
  float c = filmGrainHash12(i + vec2(0.0, 1.0), seed);
  float d = filmGrainHash12(i + vec2(1.0, 1.0), seed);
  return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float filmGrainMonoSample(vec2 fragCoord) {
  float frameStep = (u_filmGrainB.z > 0.5) ? floor(u_timer * u_filmGrainB.z) : 0.0;
  float seed = posMod(frameStep, 1024.0) * 1.37;
  float scale = max(0.5, u_filmGrainA.x);
  vec2 p = fragCoord / scale;
  float crispCell = filmGrainHash12(floor(p * 1.45), seed + 19.1);
  float smoothFine = filmGrainValueNoise(p * 1.20, seed);
  float fine = mix(crispCell, smoothFine, clamp(u_filmGrainA.w, 0.0, 1.0));
  float clump = filmGrainValueNoise(p * 0.44 + vec2(19.7, 43.1), seed + 7.3);
  float raw = mix(fine, clump, clamp(u_filmGrainA.z, 0.0, 1.0) * 0.68);
  return clamp(0.5 + (raw - 0.5) * max(0.2, u_filmGrainA.y), 0.0, 1.0);
}

vec3 shadeVeilCardFromLut(float shadeAmt, vec2 fragCoord, bool isDarkPaper) {
  float depth = clamp(u_veilDepth, 0.0, 0.85);
  vec3 signedDelta = u_veilTint - u_insideBaseColor;
  float absMax = max(abs(signedDelta.r), max(abs(signedDelta.g), abs(signedDelta.b)));
  float tintStrength = smoothstep(0.0, 0.015, absMax);
  vec3 deltaDir = (absMax > 0.0001) ? (signedDelta / absMax) * tintStrength : vec3(0.0);
  vec3 baseInside = clamp(u_insideBaseColor + deltaDir * (shadeAmt * depth), 0.0, 1.0);

  float veilGrainAmt = u_grainStrength * smoothstep(0.02, 0.45, shadeAmt);
  if (veilGrainAmt <= 0.0002) return baseInside;

  float grain = filmGrainMonoSample(fragCoord);
  float tonalLuma = isDarkPaper ? (0.34 + shadeAmt * 0.48) : (0.58 - shadeAmt * 0.28);
  float shadowBias = clamp(u_filmGrainB.x, 0.0, 1.0);
  float midPeak = clamp(u_filmGrainB.y, 0.0, 1.0);
  float shadowCurve = mix(1.0, 0.25, shadowBias * smoothstep(0.25, 0.92, tonalLuma));
  float bellDelta = (tonalLuma - midPeak) / 0.42;
  float bellCurve = exp(-(bellDelta * bellDelta));
  float tonalGate = mix(shadowCurve, bellCurve * (1.0 - 0.45 * shadowBias * tonalLuma), 0.55);
  float gMix = mix(0.5, grain, clamp(veilGrainAmt * tonalGate, 0.0, 1.0));
  return clamp(vec3(
    filmGrainSoftLight(baseInside.r, gMix),
    filmGrainSoftLight(baseInside.g, gMix),
    filmGrainSoftLight(baseInside.b, gMix)
  ), 0.0, 1.0);
}
#endif

float ignHash2(vec2 fragCoord, float frameOffset) {
  vec3 magic = vec3(0.06711056, 0.00583715, 52.9829189);
  return fract(magic.z * fract(dot(fragCoord + frameOffset * vec2(5.588238, 3.196229), magic.xy)));
}

vec3 triangularDither2(vec2 fragCoord) {
  float r1 = ignHash2(fragCoord, 0.0);
  float r2 = ignHash2(fragCoord + vec2(17.0, 31.0), 1.0);
  float g1 = ignHash2(fragCoord + vec2(59.0, 13.0), 2.0);
  float g2 = ignHash2(fragCoord + vec2(23.0, 71.0), 3.0);
  float b1 = ignHash2(fragCoord + vec2(41.0, 89.0), 4.0);
  float b2 = ignHash2(fragCoord + vec2(97.0, 53.0), 5.0);
  return vec3((r1 + r2) - 1.0, (g1 + g2) - 1.0, (b1 + b2) - 1.0) / 255.0;
}

float segDistSq1D(vec2 p, vec2 warpVec, float invWarpLenSq) {
  float t = clamp(-dot(p, warpVec) * invWarpLenSq, 0.0, 1.0);
  vec2 r = p + warpVec * t;
  return dot(r, r);
}

float minRgbWarpSegDistSq(vec2 d0, vec2 warpVec, float invWarpLenSq, vec2 rgbShiftVec, bool hasRgbShift) {
  if (invWarpLenSq <= 0.0) {
    float g = dot(d0, d0);
    if (!hasRgbShift) return g;
    vec2 dR = d0 - rgbShiftVec;
    vec2 dB = d0 + rgbShiftVec;
    return min(g, min(dot(dR, dR), dot(dB, dB)));
  }
  float g = segDistSq1D(d0, warpVec, invWarpLenSq);
  if (!hasRgbShift) return g;
  return min(g, min(segDistSq1D(d0 - rgbShiftVec, warpVec, invWarpLenSq), segDistSq1D(d0 + rgbShiftVec, warpVec, invWarpLenSq)));
}

float dotMatteFromLuma(float lumaAtDot) {
  return pow(smoothstep(u_dotMatteCurve.x, u_dotMatteCurve.y, lumaAtDot), u_dotMatteCurve.z);
}

vec2 sampleDotMatte(vec2 uv, bool isPhase2) {
#if SPEC_PHASE == 0
  vec2 zw = textureLod(u_fieldLutTexture, uv, 0.0).zw;
  return vec2(clamp(zw.y * 1.55, 0.0, 1.0), zw.x);
#elif SPEC_PHASE == 1
  float lumaAtDot = textureLod(u_fieldLutTexture, uv, 0.0).w;
  return vec2(lumaAtDot, dotMatteFromLuma(lumaAtDot));
#else
  vec4 tex = textureLod(u_fieldLutTexture, uv, 0.0);
  return isPhase2 ? vec2(tex.w, dotMatteFromLuma(tex.w)) : vec2(clamp(tex.w * 1.55, 0.0, 1.0), tex.z);
#endif
}

vec2 sampleDotSeed(vec2 uv, bool isPhase2) {
#if SPEC_PHASE == 0
  vec2 zw = textureLod(u_fieldLutTexture, uv, 0.0).zw;
  return vec2(clamp(zw.y * 1.55, 0.0, 1.0), zw.x);
#elif SPEC_PHASE == 1
  return vec2(textureLod(u_fieldLutTexture, uv, 0.0).w, 0.0);
#else
  vec4 tex = textureLod(u_fieldLutTexture, uv, 0.0);
  return isPhase2 ? vec2(tex.w, 0.0) : vec2(clamp(tex.w * 1.55, 0.0, 1.0), tex.z);
#endif
}

vec3 evalParticlesSDF(vec2 screenUv, vec2 canvasRes, float vMask, int phase) {
  if (vMask <= 0.0001) return vec3(0.0);
#if SPEC_PHASE == 1
  if (u_revealProgress >= 0.988) return vec3(0.0);
#elif SPEC_PHASE == -1
  if (phase == 1 && u_revealProgress >= 0.988) return vec3(0.0);
#endif

  vec2 basePixel = (screenUv - 0.5) * canvasRes * 0.1;
  float pxLattice = 0.1;

#if SPEC_PHASE == 1
  const bool isPhase2 = true;
  const bool hasRgbShift = false;
  vec2 rgbShiftDir = vec2(0.0);
  vec2 rgbShiftVec = vec2(0.0);
  float rgbShiftLattice = 0.0;
#else
  bool isPhase2 = (SPEC_PHASE == 0) ? false : (phase == 1);
  float rgbShiftOpacityGate = (!isPhase2) ? smoothstep(0.0, 0.05, max(0.0, u_loaderRgbOpacity)) : 0.0;
  float rgbShiftLattice = (!isPhase2) ? (max(0.0, u_loaderRgbShift) * 0.1 * rgbShiftOpacityGate) : 0.0;
  bool hasRgbShift = rgbShiftLattice > 0.0001;
  float rgbAngleRad = radians(u_loaderRgbAngle);
  vec2 rgbShiftDir = vec2(cos(rgbAngleRad), sin(rgbAngleRad));
  vec2 rgbShiftVec = rgbShiftDir * rgbShiftLattice;
#endif

  bool has2DTurb = (u_dispForce > 0.0001);
#if SPEC_PHASE == 0
  const bool has3DWave = false;
#else
  bool has3DWave = isPhase2 && (u_visibleWaveAffect > 0.0001);
#endif
  bool hasAnyNoise = has2DTurb || has3DWave;

  float localCullPx = 12.0
    + max(0.0, u_dotSize) * 0.42
    + (has2DTurb ? u_dispForce * 9.0 : 0.0)
    + abs(u_lumaWarp) * 1.1;
  vec2 uvLocalStep = vec2(localCullPx) / canvasRes;
  vec2 uvG = clamp(screenUv + vec2(u_lumaWarp * 0.5) / canvasRes, 0.0, 1.0);

#if SPEC_PHASE == 1
  float maxLumaNear = max(
    textureLod(u_fieldLutTexture, uvG, 0.0).a,
    max(
      max(
        textureLod(u_fieldLutTexture, clamp(uvG + vec2(uvLocalStep.x, 0.0), 0.0, 1.0), 0.0).a,
        textureLod(u_fieldLutTexture, clamp(uvG - vec2(uvLocalStep.x, 0.0), 0.0, 1.0), 0.0).a
      ),
      max(
        textureLod(u_fieldLutTexture, clamp(uvG + vec2(0.0, uvLocalStep.y), 0.0, 1.0), 0.0).a,
        textureLod(u_fieldLutTexture, clamp(uvG - vec2(0.0, uvLocalStep.y), 0.0, 1.0), 0.0).a
      )
    )
  );
  float maxMatteNear = dotMatteFromLuma(maxLumaNear);
#else
  float maxMatteNear = max(
    sampleDotMatte(uvG, isPhase2).y,
    max(
      max(
        sampleDotMatte(clamp(uvG + vec2(uvLocalStep.x, 0.0), 0.0, 1.0), isPhase2).y,
        sampleDotMatte(clamp(uvG - vec2(uvLocalStep.x, 0.0), 0.0, 1.0), isPhase2).y
      ),
      max(
        sampleDotMatte(clamp(uvG + vec2(0.0, uvLocalStep.y), 0.0, 1.0), isPhase2).y,
        sampleDotMatte(clamp(uvG - vec2(0.0, uvLocalStep.y), 0.0, 1.0), isPhase2).y
      )
    )
  );
  if (hasRgbShift) {
    vec2 rgbShiftUv = rgbShiftDir * (rgbShiftLattice * 10.0) / canvasRes;
    vec2 uvR = clamp(uvG - rgbShiftUv, 0.0, 1.0);
    vec2 uvB = clamp(uvG + rgbShiftUv, 0.0, 1.0);
    vec2 uvROuter = clamp(uvR - rgbShiftDir * uvLocalStep, 0.0, 1.0);
    vec2 uvBOuter = clamp(uvB + rgbShiftDir * uvLocalStep, 0.0, 1.0);
    float mR = max(sampleDotMatte(uvR, isPhase2).y, sampleDotMatte(uvROuter, isPhase2).y);
    float mB = max(sampleDotMatte(uvB, isPhase2).y, sampleDotMatte(uvBOuter, isPhase2).y);
    maxMatteNear = max(maxMatteNear, max(mR, mB));
  }
#endif
  if (maxMatteNear <= 0.0005) return vec3(0.0);

  float angleRad = radians(-u_rotationAngle);
  float cA = cos(angleRad);
  float sA = sin(angleRad);
  mat2 rotMat = mat2(cA, -sA, sA, cA);
  mat2 unrotMat = mat2(cA, sA, -sA, cA);

  float spacing = max(0.02, u_dotSpacing);
  float invSpacing = 1.0 / spacing;
  float dispForceHalf = has2DTurb ? (u_dispForce * 0.5) : 0.0;

  vec2 warpFullVec = vec2(u_lumaWarp * 0.1);
  float warpLenSq = dot(warpFullVec, warpFullVec);
  float invWarpLenSq = (warpLenSq > 1e-6) ? (1.0 / warpLenSq) : 0.0;
  vec2 unrotWarpFull = unrotMat * warpFullVec;

  float noiseFactor = clamp(u_visibleWaveAffect, 0.0, 2.0);
  float sizeMax = has3DWave ? (1.0 + 0.85 * noiseFactor) : 1.0;

  float aaWidth = pxLattice * 1.2;
  float minStableRadius = max(0.08, 0.55 * pxLattice);
  float innerFeatherCircle = 1.0 - clamp(u_edgeRadius, 0.01, 0.99);

  float maxRawRadius = max(0.0, u_dotSize) * 0.002 * max(1.0, sizeMax);
  float maxDotRadius = max(minStableRadius, maxRawRadius);
  float maxOuterRadius = max(maxDotRadius * 1.1, maxDotRadius * innerFeatherCircle + aaWidth);
  float maxOuterRadiusSq = maxOuterRadius * maxOuterRadius;

  vec2 lutSpan = max(vec2(1.0), u_noiseFieldHalfSpan);
#if SPEC_PHASE == 1 || SPEC_CLUSTER_SPLIT == 0
  const bool useClusterSplit = false;
  const int clusterCount = 1;
#elif SPEC_CLUSTER_SPLIT == 1
  const bool useClusterSplit = true;
  const int clusterCount = 3;
#else
  bool useClusterSplit = hasRgbShift && (rgbShiftLattice > 0.65);
  int clusterCount = useClusterSplit ? 3 : 1;
#endif

  float residualDisp = has2DTurb ? min(dispForceHalf, dispForceHalf * 0.22 + 0.06) : 0.0;
  float localPreRadius = maxOuterRadius + residualDisp * 1.41421356;
  float localPreRadiusSq = localPreRadius * localPreRadius;
  vec2 activeRgbReach = useClusterSplit ? vec2(0.0) : abs(unrotMat * rgbShiftVec);

  vec2 cStep = rotMat * vec2(spacing, 0.0);
  vec3 accumWeights = vec3(0.0);

  for (int clusterIdx = 0; clusterIdx < 3; clusterIdx++) {
    if (clusterIdx >= clusterCount) break;
    vec2 targetPixel = useClusterSplit
      ? (basePixel + float(clusterIdx - 1) * rgbShiftVec)
      : basePixel;

    vec2 cUv = clamp(targetPixel * 10.0 / canvasRes + 0.5, 0.0, 1.0);
    vec2 d0 = sampleDotSeed(cUv, isPhase2);
    vec2 d1 = sampleDotSeed(clamp(cUv + vec2(uvLocalStep.x, 0.0), 0.0, 1.0), isPhase2);
    vec2 d2 = sampleDotSeed(clamp(cUv - vec2(uvLocalStep.x, 0.0), 0.0, 1.0), isPhase2);
    vec2 d3 = sampleDotSeed(clamp(cUv + vec2(0.0, uvLocalStep.y), 0.0, 1.0), isPhase2);
    vec2 d4 = sampleDotSeed(clamp(cUv - vec2(0.0, uvLocalStep.y), 0.0, 1.0), isPhase2);
    float cMaxMatte = max(d0.y, max(max(d1.y, d2.y), max(d3.y, d4.y)));
    if (useClusterSplit && cMaxMatte <= 0.0005) continue;

    float minW = min(d0.x, min(min(d1.x, d2.x), min(d3.x, d4.x)));
    float maxW = max(d0.x, max(max(d1.x, d2.x), max(d3.x, d4.x)));
    float wMid = 0.5 * (minW + maxW);
    float wHalfSpan = min(0.5, 0.5 * (maxW - minW) + 0.08);

    vec2 seedDisp = has2DTurb
      ? textureLod(u_fieldLutTexture, clamp(targetPixel / (2.0 * lutSpan) + 0.5, 0.0, 1.0), 0.0).xy
      : vec2(0.0);
    vec2 p_unrot = unrotMat * ((targetPixel + warpFullVec * wMid) - seedDisp);
    bool subHasRgb = hasRgbShift && !useClusterSplit;

    float rowMaxReachY = localPreRadius + abs(unrotWarpFull.y) * wHalfSpan + (subHasRgb ? activeRgbReach.y : 0.0);
    float colMaxReachX = localPreRadius + abs(unrotWarpFull.x) * wHalfSpan + (subHasRgb ? activeRgbReach.x : 0.0);
    int rMinI = int(ceil((p_unrot.y - rowMaxReachY) * invSpacing));
    int rMaxI = int(floor((p_unrot.y + rowMaxReachY) * invSpacing));

    for (int rI = rMinI; rI <= rMaxI; rI++) {
      float row = float(rI);
      float isEven = 1.0 - fract(row * 0.5) * 2.0;
      float offset_honeycomb = isEven * spacing * 0.5;
      int cMinI = int(ceil((p_unrot.x - offset_honeycomb - colMaxReachX) * invSpacing));
      int cMaxI = int(floor((p_unrot.x - offset_honeycomb + colMaxReachX) * invSpacing));
      vec2 gridCenter = rotMat * vec2(float(cMinI) * spacing + offset_honeycomb, row * spacing);

      for (int cI = cMinI; cI <= cMaxI; cI++) {
        if (minRgbWarpSegDistSq((targetPixel - seedDisp) - gridCenter, warpFullVec, invWarpLenSq, rgbShiftVec, subHasRgb) >= localPreRadiusSq) {
          gridCenter += cStep;
          continue;
        }

        vec4 lutSamp = hasAnyNoise
          ? textureLod(u_fieldLutTexture, clamp(gridCenter / (2.0 * lutSpan) + 0.5, 0.0, 1.0), 0.0)
          : vec4(0.0, 0.0, 1.0, 0.0);
        vec2 displacedCenter = gridCenter + (has2DTurb ? lutSamp.xy : vec2(0.0));
        vec2 targetDiff = targetPixel - displacedCenter;

        if (minRgbWarpSegDistSq(targetDiff, warpFullVec, invWarpLenSq, rgbShiftVec, subHasRgb) < maxOuterRadiusSq) {
          vec2 unwarpedUv = clamp(displacedCenter * 10.0 / canvasRes + 0.5, 0.0, 1.0);
          vec2 dm = sampleDotMatte(unwarpedUv, isPhase2);
          float lumaAtDot = dm.x;
          float dotLumaMatte = dm.y;

          if (dotLumaMatte > 0.0001) {
            vec2 diff = targetDiff + warpFullVec * lumaAtDot;
            float distGSq = dot(diff, diff);
            float distRSq = distGSq;
            float distBSq = distGSq;
            float minChDistSq = distGSq;
            if (subHasRgb) {
              vec2 diffR = diff - rgbShiftVec;
              vec2 diffB = diff + rgbShiftVec;
              distRSq = dot(diffR, diffR);
              distBSq = dot(diffB, diffB);
              minChDistSq = min(distGSq, min(distRSq, distBSq));
            }

            if (minChDistSq < maxOuterRadiusSq) {
              float rawRadius = max(0.0, u_dotSize) * 0.002 * (has3DWave ? lutSamp.z : 1.0);
              float dotRadius = max(minStableRadius, rawRadius);
              float outerRadius = max(dotRadius * 1.1, dotRadius * innerFeatherCircle + aaWidth);
              float outerSq = outerRadius * outerRadius;

              if (rawRadius > 0.00001 && minChDistSq < outerSq) {
                float subpixelFade = smoothstep(0.0, minStableRadius, rawRadius);
                float innerRadius = dotRadius * innerFeatherCircle;
                float innerSq = innerRadius * innerRadius;

                if (useClusterSplit) {
                  float edgeCov = (distGSq <= innerSq) ? 1.0 : (1.0 - smoothstep(innerRadius, outerRadius, sqrt(distGSq)));
                  float covCh = edgeCov * vMask * subpixelFade;
                  if (covCh > 0.0001) {
                    float mixW = clamp(covCh * (dotLumaMatte * vMask), 0.0, 1.0);
                    if (clusterIdx == 0) accumWeights.r += mixW * (1.0 - accumWeights.r);
                    else if (clusterIdx == 1) accumWeights.g += mixW * (1.0 - accumWeights.g);
                    else accumWeights.b += mixW * (1.0 - accumWeights.b);
                  }
                } else {
                  vec3 covRGB;
                  if (subHasRgb) {
                    vec3 dists = sqrt(vec3(distRSq, distGSq, distBSq));
                    covRGB = (vec3(1.0) - smoothstep(innerRadius, outerRadius, dists)) * vMask * subpixelFade;
                  } else {
                    float edgeCov = (distGSq <= innerSq) ? 1.0 : (1.0 - smoothstep(innerRadius, outerRadius, sqrt(distGSq)));
                    covRGB = vec3(edgeCov * vMask * subpixelFade);
                  }
                  float maxCov = max(covRGB.r, max(covRGB.g, covRGB.b));
                  if (maxCov > 0.0001) {
                    vec3 dotMixRGB = clamp(covRGB * (dotLumaMatte * vMask), 0.0, 1.0);
                    accumWeights += dotMixRGB * (1.0 - accumWeights);
                  }
                }
              }
            }
          }
        }
        gridCenter += cStep;
      }
    }
  }

  return accumWeights;
}

void main() {
  int phase = (SPEC_PHASE >= 0) ? SPEC_PHASE : u_phase;
  vec2 stageFragCoord = gl_FragCoord.xy + u_fragCoordOffset;
  vec2 canvasRes = vec2(max(1.0, u_canvasWidth), max(1.0, u_canvasHeight));
  float halfSize = max(u_squareSize * 0.5, 2.0);
  vec2 halfBox = vec2(halfSize, max(halfSize / max(u_squareAspect, 0.05), 2.0));
  float minHalf = min(halfBox.x, halfBox.y);
  float revP = clamp(u_revealProgress, 0.0, 1.0);

  vec2 boxLocalFrag = (vUv - 0.5) * canvasRes + vec2(0.0, u_boxCenterYOffset);
  bool insideFitBox = abs(boxLocalFrag.x) <= (halfBox.x + 0.5) && abs(boxLocalFrag.y) <= (halfBox.y + 0.5);
  vec2 rawPhotoUv = getBoxPhotoUv(vUv, canvasRes, halfBox, u_photoAspect);
  vec3 rawBaseRgb = insideFitBox ? texture(u_rawPhotoTexture, rawPhotoUv).rgb : u_bgColor;

  float squareMask = 1.0;
  if (u_cornerRadius >= 0.0) {
    float radius = clamp(u_cornerRadius, 0.0, minHalf);
    float maskSoft = max(0.002, u_edgeFeatherSoftness);
    float dSquare = sdRoundedBox(boxLocalFrag, halfBox, radius) / minHalf;
    squareMask = (dSquare > 10.0 * maskSoft) ? 0.0 : (1.0 / (1.0 + exp(dSquare / maskSoft)));
    if (squareMask <= 0.0004) {
      FragColor = vec4(clamp(rawBaseRgb + triangularDither2(stageFragCoord), 0.0, 1.0), 1.0);
      return;
    }
  } else if (!insideFitBox) {
    FragColor = vec4(clamp(u_bgColor + triangularDither2(stageFragCoord), 0.0, 1.0), 1.0);
    return;
  }

  bool isLightCardStage = dot(u_insideBaseColor, vec3(0.299, 0.587, 0.114)) > 0.5;
  vec3 srcColor = u_particleColor * max(0.0, u_particleBoost);

#if SPEC_PHASE != 1
  if (phase == 0) {
    float entryAlpha = clamp(u_entryMix, 0.0, 1.0);
    float loaderGain = clamp(u_loaderGain, 0.0, 1.0);
    vec3 cardWithDots;

    if (loaderGain <= 0.0002) {
      cardWithDots = u_insideBaseColor;
    } else {
      float dispLuma = clamp(texture(u_fieldLutTexture, vUv).a * u_lumaGain, 0.0, 1.0) * squareMask * loaderGain;
      vec2 warpedUv = clamp(vUv + dispLuma * (vec2(u_lumaWarp) / canvasRes), 0.0, 1.0);
      float warpedVeilShade = clamp(texture(u_fieldLutTexture, warpedUv).a, 0.0, 1.0) * loaderGain;
      vec3 insideCol = shadeVeilCardFromLut(warpedVeilShade, stageFragCoord, !isLightCardStage);

      float vMask = clamp(u_particlesVisibility, 0.0, 1.0) * squareMask * loaderGain;
      vec3 pWeights = evalParticlesSDF(vUv, canvasRes, vMask, 0);
      float rgbOp = clamp(u_loaderRgbOpacity, 0.0, 1.0);
      float pAvg = (pWeights.r + pWeights.g + pWeights.b) * 0.3333333;
      vec3 effectiveWeights = mix(vec3(pAvg), pWeights, rgbOp);
      vec3 pChroma = (
        u_loaderRgbColorA * (pWeights.r - pAvg) +
        u_loaderRgbColorB * (pWeights.g - pAvg) +
        u_loaderRgbColorC * (pWeights.b - pAvg)
      ) * rgbOp;

      float prismBoost = clamp(u_particleBoost, 0.25, 2.0);
      float bgLum = dot(insideCol, vec3(0.299, 0.587, 0.114));
      vec3 blendedDots;
      float loaderPrism;
      if (isLightCardStage) {
        blendedDots = mix(insideCol, clamp(u_particleColor, 0.0, 1.0), clamp(0.72 * max(0.25, u_particleBoost * 0.85), 0.0, 0.94));
        loaderPrism = smoothstep(0.42, 0.90, bgLum) * 0.44 * prismBoost;
      } else {
        blendedDots = clamp(insideCol + clamp(srcColor, 0.0, 1.0), 0.0, 1.0);
        loaderPrism = max(smoothstep(0.42, 0.90, bgLum), smoothstep(0.08, 0.48, bgLum)) * 0.44 * prismBoost;
      }

      cardWithDots = clamp(mix(insideCol, blendedDots, effectiveWeights) + pChroma * loaderPrism, 0.0, 1.0);
    }

    vec3 veiledCol = mix(rawBaseRgb, cardWithDots, squareMask * entryAlpha);
    FragColor = vec4(clamp(veiledCol + triangularDither2(stageFragCoord), 0.0, 1.0), 1.0);
    return;
  }
#endif

#if SPEC_PHASE != 0
  vec2 preLumaUv = getBoxPhotoUv(vUv, canvasRes, halfBox, u_photoAspect);
  float dispLuma = texture(u_reveal1DLut, vec2(texture(u_lumaImageTexture, preLumaUv).a, 0.5)).x;
  vec2 warpedUv = vUv + dispLuma * (vec2(u_lumaWarp) / canvasRes);

  float veilWarpTaper = smoothstep(0.0, 0.16, revP) * (1.0 - smoothstep(0.48, 0.97, revP));
  vec2 revealScreenUv = mix(vUv, warpedUv, veilWarpTaper);
  vec2 warpedPhotoUv = getBoxPhotoUv(revealScreenUv, canvasRes, halfBox, u_photoAspect);

  vec3 rawPhotoRgb = texture(u_photoTexture, warpedPhotoUv).rgb;
  float blurLuma = texture(u_lumaImageTexture, warpedPhotoUv).a;
  vec4 revCurve = texture(u_reveal1DLut, vec2(blurLuma, 0.5));
  float procLuma = revCurve.x;
  float veil = revCurve.y;
  float crestShadowLift = revCurve.z;

  vec3 targetVeilColor = isLightCardStage ? vec3(1.0) : u_insideBaseColor;
  vec3 veilSurface = mix(u_insideBaseColor, targetVeilColor, smoothstep(0.0, 0.28, revP));
  vec3 veiledPhoto = mix(rawPhotoRgb, veilSurface, veil);

  vec3 b = clamp(veiledPhoto, 0.0, 1.0);
  vec3 layer01Rgb = b;
  if (procLuma > 0.0002 && u_gradientOpacity > 0.0002) {
    float fScalar = clamp(procLuma * 0.94, 0.0, 1.0);
    float denom = max(0.001, 1.0 - pow(fScalar, 2.2) * clamp(u_dodgeBurn, 0.0, 1.0));
    vec3 linB = pow(b, vec3(2.2)) + vec3(crestShadowLift);
    vec3 dodgedRgb = pow(clamp(linB / denom, 0.0, 1.0), vec3(0.45454545));
    layer01Rgb = mix(b, dodgedRgb, clamp(u_gradientOpacity, 0.0, 1.0));
  }

  float dotTailFade = 1.0 - smoothstep(0.76, 0.99, revP);
  float vMask = (dotTailFade > 0.0002) ? (clamp(u_particlesVisibility, 0.0, 1.0) * squareMask) : 0.0;
  float pWeight = (vMask > 0.0001) ? evalParticlesSDF(vUv, canvasRes, vMask, 1).g : 0.0;
  vec3 dotBlend = clamp(layer01Rgb + clamp(srcColor, 0.0, 1.0), 0.0, 1.0);
  vec3 photoRevealInside = clamp(mix(layer01Rgb, dotBlend, pWeight * dotTailFade), 0.0, 1.0);

  float loaderToRev = smoothstep(0.0, 0.16, revP);
  vec3 targetInside = mix(u_insideBaseColor, photoRevealInside, loaderToRev);
  vec3 targetOutside = insideFitBox ? texture(u_photoTexture, rawPhotoUv).rgb : u_bgColor;
  vec3 composedRGB = mix(targetOutside, targetInside, squareMask);
  // True transparent Apparition cutout: once the expanding wave crest, veil, and honeycomb
  // pockets have passed a pixel, smoothly drop overlay alpha to 0.0 (premultiplied) so the
  // live 120fps flowing RedactionMistOverlay underneath shines through immediately with zero pop.
  float effectCover = max(
    max(veil, clamp(procLuma * 2.2, 0.0, 1.0)),
    clamp(pWeight * dotTailFade * 1.4, 0.0, 1.0)
  );
  float revealCutout = smoothstep(0.015, 0.22, effectCover);
  float overlayAlpha = mix(1.0, revealCutout, smoothstep(0.08, 0.22, revP));
  vec3 finalRgb = clamp(composedRGB + triangularDither2(stageFragCoord), 0.0, 1.0);
  FragColor = vec4(finalRgb * overlayAlpha, overlayAlpha);
#endif
}
"""
    }
}
