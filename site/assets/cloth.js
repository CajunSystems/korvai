// The cloth on the front page: silk, thread by thread. What it shows depends only on the time that it is given, in seconds,
// so the scene can be paused, replayed, or shown at its end. The colours are those of the logo.
export const LENGTH = 14;

const VERTEX = `#version 300 es
void main() { gl_Position = vec4(vec2(gl_VertexID == 1 ? 3 : -1, gl_VertexID == 2 ? 3 : -1), 0, 1); }`;

// One unit is one thread. The upright threads are the warp, those across are the weft. Body and border meet at x = 0, and
// the border's weft reaches into the body in the steps of a temple spire.
const FRAGMENT = `#version 300 es
precision highp float;
uniform vec2 size;
uniform vec3 look;       // where the camera points, and how many threads high the view is
uniform float tilt, gap, fell, flight, folds, phase, sweep;
uniform vec3 touch;      // where the pointer is, and how lively it was
out vec4 color;

const float PI = 3.14159265, R = 0.43, WAVE = 0.3;
const vec3 MAROON = vec3(0.195, 0.0060, 0.0307), WINE = vec3(0.27, 0.0085, 0.034), GOLD = vec3(0.92, 0.335, 0.016), BLUSH = vec3(0.92, 0.60, 0.54);

float hash(vec2 p) { p = fract(p * vec2(0.1031, 0.1030)); p += dot(p, p.yx + 33.33); return fract((p.x + p.y) * p.x); }

float fold(vec2 p) {
  float d = length(p - touch.xy) / look.z;
  p.x -= 48.0;   // so that the mark ends up in the light
  float z = folds * (6.4 * sin(p.x * 0.052 + p.y * 0.021 + phase * 0.8) + 4.2 * sin(p.x * 0.031 - p.y * 0.066 - phase * 0.62 + 1.3)
    + 1.1 * sin(p.x * 0.121 + p.y * 0.052 + phase * 1.15 + 0.6));
  return z + touch.z * look.z * 0.022 * cos(d * 26.0 - phase * 5.0) * exp(-d * d * 22.0);
}

float capsule(vec2 p, vec2 a, vec2 b) {
  vec2 q = p - a, d = b - a;
  return length(q - d * clamp(dot(q, d) / dot(d, d), 0.0, 1.0));
}

// How far the border reaches into the body in a row.
float spire(float j) {
  float up = 1.0 - abs(2.0 * fract((j + 14.0) / 28.0) - 1.0);
  return floor(19.0 * pow(up, 1.35)) + mod(j, 2.0);
}

// What is brocaded on the body: 0 nothing, 1 gold, 2 blush. The mark has the measures of assets/logo.
float bodyMotif(vec2 c) {
  vec2 m = vec2(c.x + 65.0, 22.0 - c.y) * 15.0;
  float gold = capsule(m, vec2(0, 230), vec2(428, 658));
  if (gold < 89.0) return 1.0;
  if (gold > 111.0 && (capsule(m, vec2(0), vec2(0, 658)) < 89.0 || (capsule(m, vec2(178, 250), vec2(428, 0)) < 89.0))) return 2.0;
  if (c.x > -27.0) return 0.0;
  vec2 cell = vec2(30, 28), g = vec2(c.x + 48.0, c.y);
  g.x += mod(floor(g.y / cell.y + 0.5), 2.0) * 15.0;
  vec2 at = floor(g / cell + 0.5);
  if (abs(at.x) < 1.5 && abs(at.y) < 1.5) return 0.0;
  g = abs(g - at * cell);
  float d = g.x + g.y;
  return d < 1.5 || (d > 2.5 && d < 4.5) ? 1.0 : 0.0;
}

// The border is gold, with maroon lines and diamonds.
float borderMotif(vec2 c) {
  float x = c.x;
  if ((x > 2.0 && x < 5.0) || (x > 23.0 && x < 26.0) || (x > 27.0 && x < 29.0) || (x > 66.0 && x < 69.0)) return 1.0;
  if (x < 23.0) { float d = abs(x - 14.0) + abs(mod(c.y, 14.0) - 7.0); return (d > 4.0 && d < 6.5) || d < 1.5 ? 1.0 : 0.0; }
  if (x > 29.0 && x < 66.0) {
    float d = abs(x - 47.5) + abs(mod(c.y, 34.0) - 17.0) * 1.05;
    return (d > 14.0 && d < 17.0) || (d > 8.0 && d < 10.0) || d < 3.5 ? 1.0 : 0.0;
  }
  return 0.0;
}

float best; vec3 lit; vec3 L, V, N0;

// Silk shines across its threads: the brighter, the closer the thread is to a right angle with the light.
vec3 silk(vec3 base, vec3 n, vec3 t, float metal, float glint) {
  vec3 h = normalize(L + V);
  float a = dot(t, h), across = sqrt(max(0.0, 1.0 - a * a)), face = max(dot(n, L), 0.0);
  float s = pow(across, mix(30.0, 44.0, metal)) * face;
  return base * (0.05 + 0.60 * face * face) + mix(base * 1.9 + vec3(0.06, 0.016, 0.018), base * 1.3 + vec3(0.30, 0.14, 0.05), metal) * s * mix(0.8, 1.1, metal) * glint;
}

void thread(float z, vec3 base, float across, float slope, bool warp, float metal, vec2 id, float along) {
  if (abs(across) > 1.0) return;
  z += R * sqrt(1.0 - across * across);
  if (z < best) return;
  best = z;
  float ply = 0.86 + 0.14 * sin((along * 2.6 + across * 0.9) * PI * 2.0);
  float own = 0.88 + 0.24 * hash(id + (warp ? 7.0 : 91.0));
  vec3 n = normalize(N0 + (warp ? vec3(across * 0.85, -slope, 0) : vec3(-slope, across * 0.85, 0)));
  vec3 t = warp ? vec3(0, 1, slope) : vec3(1, 0, slope);
  t = normalize(t - N0 * dot(t, N0) + vec3(0, 0, slope));
  float shade = mix(0.22, 1.0, smoothstep(-0.32, 0.55, z));
  lit = silk(base * ply * own, n, t, metal, 0.8 + 0.5 * hash(id * 1.7)) * shade;
}

void main() {
  vec2 s = (gl_FragCoord.xy - 0.5 * size) / size.y;
  // The camera stands back and leans over the cloth.
  float far = look.z * 1.9;
  vec3 eye = vec3(look.x, look.y - sin(tilt) * far, cos(tilt) * far);
  vec3 ray = normalize(vec3(s.x, s.y * cos(tilt) + 1.9 * sin(tilt), s.y * sin(tilt) - 1.9 * cos(tilt)));
  vec2 p = eye.xy - ray.xy * eye.z / ray.z;
  float z = 0.0;
  for (int k = 0; k < 4; k++) { z = fold(p); p = eye.xy + ray.xy * (z - eye.z) / ray.z; }
  z = fold(p);
  vec2 grad = vec2(fold(p + vec2(0.5, 0)) - z, fold(p + vec2(0, 0.5)) - z) * 2.0;
  N0 = normalize(vec3(-grad, 1));
  V = -ray;
  L = normalize(vec3(sweep + (touch.x - look.x) / look.z * 0.5 * touch.z, 0.35, 1.0));

  float wide = max(length(dFdx(p)), length(dFdy(p))), blur = smoothstep(0.17, 0.5, wide);
  float half_ = look.z * size.x / size.y * 0.75 + 6.0;

  float j = floor(p.y), v = p.y - j - 0.5;
  float xb = p.x + gap, xr = p.x - gap;                 // the same point in the body, and in the border
  float ib = floor(xb), ir = floor(xr);
  float ub = xb - ib - 0.5, ur = xr - ir - 0.5;
  float edge = -spire(j);

  // Each weft flies in from its own side.
  float gone = clamp((fell - j) / flight, 0.0, 1.0);
  gone = gone * gone * (3.0 - 2.0 * gone);
  float left = look.x - half_, right = look.x + half_;
  bool bodyWeft = gone > 0.0 && xb < min(edge, mix(left, edge, gone) + gap * gone) && xb < edge;
  bool borderWeft = gone > 0.0 && xr > max(edge, mix(right, edge, gone));
  bool bodyWarp = ib < 0.0, borderWarp = ir >= 0.0;
  float joined = 1.0 - smoothstep(0.0, 1.5, gap);
  bool spired = borderWeft && ir < 0.0;

  best = -9.0; lit = vec3(0);
  vec3 mean = vec3(0); float cover = 0.0;
  vec3 upT = normalize(vec3(0, 1, grad.y)), overT = normalize(vec3(1, 0, grad.x));

  if (bodyWarp) {
    bool crossed = bodyWeft || (spired && joined > 0.5);
    float motif = bodyWeft ? bodyMotif(vec2(ib, j) + 0.5) : 0.0;
    bool floats = motif > 0.0 || (spired && !bodyWeft);
    float up = floats ? (mod(ib + 2.0 * j, 5.0) < 0.5 ? 1.0 : -1.0) : mod(ib + j, 2.0) * 2.0 - 1.0;
    float on = crossed ? 1.0 : 0.0;
    vec3 weft = motif > 1.5 ? BLUSH : motif > 0.5 ? GOLD : WINE;
    thread(on * WAVE * up * cos(PI * v), MAROON, ub / R, -on * WAVE * up * PI * sin(PI * v) * 0.5, true, 0.0, vec2(ib, 0), p.y * 0.5);
    mean = silk(MAROON, N0, upT, 0.0, 0.9); cover = 0.84;
    if (bodyWeft) {
      float wave = floats ? 0.55 + 0.45 * cos(PI * ub) : cos(PI * ub);
      thread(-WAVE * up * wave, weft, v / R, WAVE * up * PI * sin(PI * ub) * (floats ? 0.2 : 0.5), false, motif == 1.0 ? 1.0 : motif > 0.0 ? 0.4 : 0.0, vec2(motif, j), xb * 0.5);
      mean = mix(mean, silk(weft, N0, overT, motif == 1.0 ? 1.0 : 0.0, 0.9), floats ? 0.85 : 0.5) * 0.82; cover = 1.0;
    }
  } else if (borderWarp) {
    float motif = borderMotif(vec2(ir, j) + 0.5);
    float up = motif > 0.0 ? (mod(ir + 2.0 * j, 5.0) < 0.5 ? -1.0 : 1.0) : mod(ir + j, 2.0) * 2.0 - 1.0;
    float on = borderWeft ? 1.0 : 0.0;
    vec3 warp = motif > 0.0 && borderWeft ? WINE : GOLD * vec3(0.72, 0.62, 0.55);
    float metal = motif > 0.0 ? 0.0 : 0.7;
    thread(on * WAVE * up * cos(PI * v), warp, ur / R, -on * WAVE * up * PI * sin(PI * v) * 0.5, true, metal, vec2(ir, 3), p.y * 0.5);
    mean = silk(warp, N0, upT, metal, 0.9); cover = 0.84;
    if (borderWeft) { mean = mix(silk(GOLD, N0, overT, 1.0, 0.9), mean, motif > 0.0 ? 0.85 : 0.5) * 0.82; cover = 1.0; }
  }
  if (borderWeft) {
    float up = ir < 0.0 ? (mod(ib + 2.0 * j, 5.0) < 0.5 ? 1.0 : -1.0) * joined - 2.6 * (1.0 - joined)
      : borderMotif(vec2(ir, j) + 0.5) > 0.0 ? (mod(ir + 2.0 * j, 5.0) < 0.5 ? -1.0 : 1.0) : mod(ir + j, 2.0) * 2.0 - 1.0;
    float u = ir < 0.0 ? ub : ur;
    thread(-WAVE * up * (ir < 0.0 ? 0.55 + 0.45 * cos(PI * u) : cos(PI * u)), GOLD, v / R, WAVE * up * PI * sin(PI * u) * (ir < 0.0 ? 0.2 * joined : 0.5), false, 1.0, vec2(5, j), xr * 0.5);
    if (ir < 0.0) { mean = silk(GOLD, N0, overT, 1.0, 0.9) * 0.8; cover = max(cover, 0.84); }
  }

  bool dense = (bodyWarp && bodyWeft) || (borderWarp && borderWeft) || (spired && bodyWarp && joined > 0.5);
  // Between the threads there is shadow in the cloth, and nothing where it is not woven yet.
  float sharp = best > -8.0 ? 1.0 : dense ? 1.0 : 0.0;
  if (best < -8.0) lit = MAROON * 0.08;
  float alpha = mix(sharp, cover, blur);
  vec3 c = mix(lit, mean, blur);
  // The sheen of the whole cloth, which runs along its folds.
  float slant = dot(normalize(vec3(1, 0.25, grad.x + 0.25 * grad.y)), normalize(L + V));
  c *= mix(1.0, 0.40 + 1.45 * exp(-slant * slant * 26.0), min(folds + touch.z, 1.0) * 0.9);
  c = c * 1.25 / (1.0 + 0.32 * c);
  c = mix(c * 12.92, 1.055 * pow(max(c, vec3(0.0031308)), vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
  color = vec4(clamp(c, 0.0, 1.0) * alpha, alpha);
}`;

const mix = (a, b, f) => a + (b - a) * f;
const ease = (t, from, to) => { const f = Math.min(1, Math.max(0, (t - from) / (to - from))); return f * f * f * (f * (6 * f - 15) + 10); };

/** Where everything is at a time. `aspect` is the width of the view by its height. */
function pose(t, aspect) {
  const back = ease(t, 6.2, 10.6), join = ease(t, 4.3, 5.9), calm = Math.min(1, Math.max(0, (t - 9) / 5));
  // A narrow view stands further back, so that the mark and the border both fit.
  const near = mix(15, 24, ease(t, 0, 6.4)) * Math.min(1.5, Math.max(1, 1.5 / aspect)), far = Math.max(98, 92 / aspect);

  return {
    look: [mix(mix(-4, -9, join), mix(-34, -50, Math.min(1, Math.max(0, (aspect - 0.8) / 1.4))), back), mix(mix(-1, 2, t / 6), 0, back), near * Math.pow(far / near, back)],
    tilt: mix(mix(0.72, 0.55, join), 0.3, back),
    gap: 5.5 * (1 - join),
    fell: mix(-9, 13, Math.min(1, t / 6.2)) + 210 * Math.pow(Math.max(0, (t - 6.2) / 4), 2),
    flight: mix(3.2, 26, back),
    folds: mix(0.03, 1, ease(t, 6.4, 11)),
    phase: t < 9 ? t : 9 + 2.5 * (1 - (1 - calm) ** 2),
    sweep: mix(-0.9, 0.28, ease(t, 0, 13.5)) + 0.5 * Math.sin(Math.PI * ease(t, 7.5, 13.5)),
  };
}

/** Draws on a canvas, or returns null where there is no WebGL. */
export function cloth(canvas) {
  const gl = canvas.getContext("webgl2", { antialias: false, premultipliedAlpha: true });
  if (!gl) return null;
  const program = gl.createProgram();
  for (const [kind, text] of [[gl.VERTEX_SHADER, VERTEX], [gl.FRAGMENT_SHADER, FRAGMENT]]) {
    const shader = gl.createShader(kind);
    gl.shaderSource(shader, text);
    gl.compileShader(shader);
    gl.attachShader(program, shader);
  }
  gl.linkProgram(program);
  if (!gl.getProgramParameter(program, gl.LINK_STATUS)) {
    if (!gl.isContextLost()) console.warn(gl.getAttachedShaders(program).map(s => gl.getShaderInfoLog(s)).join("\n"));
    return null;
  }
  gl.useProgram(program);
  const at = name => gl.getUniformLocation(program, name);
  const names = ["size", "look", "tilt", "gap", "fell", "flight", "folds", "phase", "sweep", "touch"];
  const u = Object.fromEntries(names.map(n => [n, at(n)]));
  let share = 1;
  return {
    /** For a machine that cannot keep up: fewer pixels, down to a third of them. */
    coarser() { share = Math.max(0.58, share * 0.85); },
    /** `touch` is where the pointer is, from -0.5 to 0.5 upwards and in heights sideways, and how lively. `extra` is time that only the folds get. */
    draw(t, touch = [0, 0, 0], extra = 0) {
      const dense = Math.min(Math.max(devicePixelRatio, 1.5), 2) * share;   // finer than a plain screen, which smooths the threads
      const w = Math.round(canvas.clientWidth * dense), h = Math.round(canvas.clientHeight * dense);
      if (!w || !h) return;
      if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
      const q = pose(t, w / h);
      gl.viewport(0, 0, w, h);
      gl.uniform2f(u.size, w, h);
      gl.uniform3f(u.look, ...q.look);
      gl.uniform3f(u.touch, q.look[0] + touch[0] * q.look[2], q.look[1] + touch[1] * q.look[2] / Math.cos(q.tilt), touch[2]);
      for (const n of ["tilt", "gap", "fell", "flight", "folds", "sweep"]) gl.uniform1f(u[n], q[n]);
      gl.uniform1f(u.phase, q.phase + extra);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
    },
  };
}
