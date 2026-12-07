#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vUv; varying vec4 vClip; varying float vDepth;
uniform sampler2D uGlyph; uniform samplerExternalOES uCam; uniform sampler2D uDepth;
uniform vec2 uC0; uniform vec2 uC1; uniform vec2 uC2; uniform vec2 uC3;
uniform float uDepthOn;
uniform float uBlend;    // camouflage: 0 = its own colour, 1 = the room's colours behind it (only a faint relief shows)
uniform vec3 uColor;     // its own colour
uniform float uFound;    // 0..1: found = lit gold with a soft glow
uniform float uTexColor; // 1 = the picture brings its own colours (the guide)
uniform float uTime; uniform float uAlpha; uniform float uSeed;
vec2 camUv(vec2 ndc){ vec2 s = ndc * 0.5 + 0.5; return mix(mix(uC0, uC1, s.x), mix(uC2, uC3, s.x), s.y); }
void main(){
  vec2 cu = camUv(vClip.xy / vClip.w);
  // hidden behind real things (Google AR depth, steadied like Camufauna's: a gap that grows with distance)
  float vis = 1.0;
  if (uDepthOn > 0.5) {
    highp vec2 ra = texture2D(uDepth, cu).ra;
    highp float mm = floor(dot(ra, vec2(255.0, 65280.0)) + 0.5);
    highp float unsure = step(32767.5, mm);
    highp float realM = (mm - unsure * 32768.0) / 1000.0;
    float gap = (0.25 + 0.12 * vDepth) * (1.0 + unsure);
    if (realM > 0.05) vis = clamp((realM - vDepth + gap) / 0.15, 0.0, 1.0);
  }
  vec4 tx = texture2D(uGlyph, vUv);
  float a = tx.a;
  if (uTexColor > 0.5) {
    if (a * vis < 0.02) discard;
    gl_FragColor = vec4(tx.rgb / max(a, 0.001), a * vis * uAlpha);
    return;
  }
  // relief: the letter's edges catch a light from the upper left (the only tell when it is fully camouflaged)
  float d = 0.008;
  float gx = texture2D(uGlyph, vUv + vec2(d, 0.0)).a - texture2D(uGlyph, vUv - vec2(d, 0.0)).a;
  float gy = texture2D(uGlyph, vUv + vec2(0.0, d)).a - texture2D(uGlyph, vUv - vec2(0.0, d)).a;
  float shade = -0.55 * gx - 0.75 * gy;
  vec3 bg = (texture2D(uCam, cu + vec2(0.012, 0.012)).rgb + texture2D(uCam, cu + vec2(-0.012, 0.012)).rgb
           + texture2D(uCam, cu + vec2(0.012, -0.012)).rgb + texture2D(uCam, cu + vec2(-0.012, -0.012)).rgb) * 0.25;
  vec3 own = uColor * (1.0 + 0.35 * shade);
  vec3 hid = bg * (1.0 + 0.45 * shade);
  vec3 col = mix(own, hid, uBlend);
  // found: warm gold from top to bottom, a light sweeping across, and a glow around it
  vec3 gold = mix(vec3(1.0, 0.93, 0.62), vec3(1.0, 0.48, 0.22), vUv.y);
  float sweep = smoothstep(0.92, 1.0, fract(uTime * 0.35 + uSeed + vUv.x * 0.35 - vUv.y * 0.25));
  gold = gold * (1.0 + 0.4 * shade) + vec3(1.0, 0.97, 0.85) * sweep * 0.9;
  col = mix(col, gold, uFound);
  float glow = texture2D(uGlyph, vUv, 3.0).a * uFound * (0.55 + 0.15 * sin(uTime * 2.0 + uSeed * 6.0));
  float outA = max(a, glow);
  vec3 halo = vec3(1.0, 0.6, 0.3);
  vec3 rgb = mix(halo, col, a / max(outA, 0.001));
  if (outA * vis < 0.02) discard;
  gl_FragColor = vec4(rgb, outA * vis * uAlpha);
}
