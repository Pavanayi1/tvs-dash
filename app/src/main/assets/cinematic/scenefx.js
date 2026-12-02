/*
 * Light, weather and effects for the cinematic 3D replay (PROTOTYPE).
 *
 *  - Sun: real position for the ride's place and time (SunCalc formulas).
 *  - Atmosphere: sky colours, sun colour, fog and haze from the sun height,
 *    the season, the latitude and (when it can be fetched) the actual weather.
 *    Dawn gets one of a few golden-hour moods (gold, rose, crimson, amber)
 *    picked per ride, so films don't all look the same.
 *  - Three WebGL layers MapLibre doesn't have: water with moving waves, sky
 *    reflection and sun glints; clouds that gather over hills and show when
 *    the camera pulls back; and a final pass for sun glow, distance fog and
 *    colour grading.
 *
 * Everything takes film time and ride time as input, never the wall clock,
 * so a rendered video matches live playback frame for frame.
 */
'use strict';

(function (root) {
  const D2R = Math.PI / 180, R2D = 180 / Math.PI;
  const clamp = (v, a, b) => Math.max(a, Math.min(b, v));
  const lerp = (a, b, u) => a + (b - a) * u;
  const smooth = (a, b, x) => { const u = clamp((x - a) / (b - a), 0, 1); return u * u * (3 - 2 * u); };

  // ---- colour helpers --------------------------------------------------------

  const hex = h => [1, 3, 5].map(i => parseInt(h.substr(i, 2), 16) / 255);
  const toHex = c => '#' + c.map(v => Math.round(clamp(v, 0, 1) * 255).toString(16).padStart(2, '0')).join('');
  const mix = (a, b, u) => a.map((v, i) => lerp(v, b[i], u));
  const scale = (a, k) => a.map(v => v * k);

  // ---- sun -------------------------------------------------------------------

  /** Sun altitude and azimuth (degrees; azimuth clockwise from north) at epoch ms. */
  function sunPosition(ms, lat, lon) {
    const d = ms / 864e5 - 0.5 + 2440588 - 2451545;
    const M = D2R * (357.5291 + 0.98560028 * d);
    const C = D2R * (1.9148 * Math.sin(M) + 0.02 * Math.sin(2 * M) + 0.0003 * Math.sin(3 * M));
    const L = M + C + D2R * 102.9372 + Math.PI;
    const e = D2R * 23.4397;
    const dec = Math.asin(Math.sin(e) * Math.sin(L));
    const ra = Math.atan2(Math.sin(L) * Math.cos(e), Math.cos(L));
    const th = D2R * (280.16 + 360.9856235 * d) + D2R * lon;
    const H = th - ra, phi = D2R * lat;
    const alt = Math.asin(Math.sin(phi) * Math.sin(dec) + Math.cos(phi) * Math.cos(dec) * Math.cos(H));
    const az = Math.atan2(Math.sin(H), Math.cos(H) * Math.sin(phi) - Math.tan(dec) * Math.cos(phi));
    return { alt: alt * R2D, az: (az * R2D + 180 + 360) % 360 };
  }

  function sunVector(alt, az) {
    const a = alt * D2R, z = az * D2R;
    return [Math.sin(z) * Math.cos(a), Math.cos(z) * Math.cos(a), Math.sin(a)];
  }

  // ---- weather ---------------------------------------------------------------

  /**
   * Hourly weather around the ride from Open-Meteo (free, no key). Location is
   * rounded to 0.1 degree (~10 km) and only the ride's date is sent. Returns
   * null when offline; the look then falls back to season/time-of-day rules.
   */
  async function fetchWeather(ms, lat, lon, log) {
    const day = new Date(ms).toISOString().slice(0, 10);
    const la = lat.toFixed(1), lo = lon.toFixed(1);
    const hourly = 'weather_code,cloud_cover,relative_humidity_2m,visibility';
    const urls = [
      `https://api.open-meteo.com/v1/forecast?latitude=${la}&longitude=${lo}&hourly=${hourly}&start_date=${day}&end_date=${day}&timezone=GMT`,
      `https://archive-api.open-meteo.com/v1/archive?latitude=${la}&longitude=${lo}&hourly=weather_code,cloud_cover,relative_humidity_2m&start_date=${day}&end_date=${day}&timezone=GMT`,
    ];
    for (const url of urls) {
      try {
        const ctrl = new AbortController();
        const timer = setTimeout(() => ctrl.abort(), 6000);
        const res = await fetch(url, { signal: ctrl.signal });
        clearTimeout(timer);
        if (!res.ok) continue;
        const j = await res.json();
        if (!j.hourly || !j.hourly.time) continue;
        const h = j.hourly;
        const rows = h.time.map((t, i) => ({
          ms: Date.parse(t + 'Z'),
          code: h.weather_code ? h.weather_code[i] : null,
          cloud: h.cloud_cover ? h.cloud_cover[i] : null,
          rh: h.relative_humidity_2m ? h.relative_humidity_2m[i] : null,
          vis: h.visibility ? h.visibility[i] : null,
        })).filter(r => r.cloud !== null);
        if (rows.length) return rows;
      } catch (e) { log && log('weather: ' + e); }
    }
    return null;
  }

  function weatherAt(rows, ms) {
    if (!rows || !rows.length) return null;
    let best = rows[0];
    for (const r of rows) if (Math.abs(r.ms - ms) < Math.abs(best.ms - ms)) best = r;
    return Math.abs(best.ms - ms) < 3 * 3600e3 ? best : null;
  }

  // ---- look of the sky by sun height -----------------------------------------

  // Dawn/dusk moods; one is picked per ride.
  const MOODS = {
    gold: { horizon: '#ffb36b', sun: '#ffc27a' },
    rose: { horizon: '#f39ab4', sun: '#ffb3a0' },
    crimson: { horizon: '#ff6b4f', sun: '#ff8d5e' },
    amber: { horizon: '#ffa14a', sun: '#ffb25a' },
  };

  function keyframes(mood) {
    const m = MOODS[mood] || MOODS.gold;
    return [
      { alt: -12, zenith: '#03050c', horizon: '#0a1124', sun: '#6f86b8', light: 0.1, grade: '#8496d6', gradeAmt: 0.22, bright: 0.86, glow: 0.0 },
      { alt: -7, zenith: '#080d22', horizon: '#18224a', sun: '#7d8fc4', light: 0.14, grade: '#8e9fdc', gradeAmt: 0.2, bright: 0.88, glow: 0.12 },
      { alt: -4, zenith: '#141c3c', horizon: toHex(mix(hex('#3a4570'), hex(m.horizon), 0.45)), sun: toHex(scale(hex(m.sun), 0.75)), light: 0.2, grade: '#a7b3e6', gradeAmt: 0.24, bright: 0.74, glow: 0.55 },
      { alt: 0, zenith: '#26386a', horizon: m.horizon, sun: m.sun, light: 0.3, grade: m.sun, gradeAmt: 0.24, bright: 0.84, glow: 1.0 },
      { alt: 6, zenith: '#3a5c92', horizon: toHex(mix(hex(m.horizon), hex('#ffdcae'), 0.3)), sun: m.sun, light: 0.38, grade: m.sun, gradeAmt: 0.17, bright: 0.92, glow: 0.85 },
      { alt: 15, zenith: '#4a78b5', horizon: '#cfe0f0', sun: '#fff0d8', light: 0.42, grade: '#fff3e0', gradeAmt: 0.08, bright: 0.98, glow: 0.45 },
      { alt: 40, zenith: '#3f7cc9', horizon: '#c6dcf1', sun: '#ffffff', light: 0.46, grade: '#ffffff', gradeAmt: 0.0, bright: 1.0, glow: 0.28 },
    ];
  }

  function paletteAt(alt, mood) {
    const k = keyframes(mood);
    if (alt <= k[0].alt) return k[0];
    for (let i = 1; i < k.length; i++) {
      if (alt <= k[i].alt) {
        const a = k[i - 1], b = k[i], u = (alt - a.alt) / (b.alt - a.alt);
        const out = {};
        for (const key of Object.keys(a)) {
          out[key] = typeof a[key] === 'number' ? lerp(a[key], b[key], u) : toHex(mix(hex(a[key]), hex(b[key]), u));
        }
        return out;
      }
    }
    return k[k.length - 1];
  }

  /** Solar (sun-clock) hour at the place: local time without needing a timezone. */
  function solarHour(ms, lon) {
    const d = new Date(ms);
    return (((d.getUTCHours() + d.getUTCMinutes() / 60 + lon / 15) % 24) + 24) % 24;
  }

  /**
   * Morning fog: roughly 5:00 to 7:30 most of the year, until about 9:00 in
   * winter (Nov-Feb north of the equator, May-Aug south of it), weaker right
   * at the equator. Real weather overrides it when known.
   */
  function fogAmount(ms, lat, lon, wx) {
    const h = solarHour(ms, lon);
    const month = new Date(ms + lon / 15 * 3600e3).getUTCMonth() + 1;
    const winter = lat >= 0 ? (month >= 11 || month <= 2) : (month >= 5 && month <= 8);
    const tropical = Math.abs(lat) < 10;
    const end = winter ? 9.0 : 7.5;
    const amp = (winter ? 0.85 : 0.55) * (tropical && !winter ? 0.8 : 1);
    let fog = amp * smooth(4.3, 5.4, h) * (1 - smooth(6.6, end, h));
    if (wx) {
      if (wx.code === 45 || wx.code === 48) fog = Math.max(fog, 0.9);
      if (wx.vis != null) fog = Math.max(fog * 0.5, clamp(1 - (wx.vis - 1500) / 9000, 0, 1));
      if (wx.rh != null) {
        if (wx.rh < 65) fog *= 0.35;
        else if (wx.rh > 92) fog = Math.max(fog, 0.35 * smooth(4.3, 5.4, h) * (1 - smooth(7, end + 1, h)));
      }
    }
    return clamp(fog, 0, 1);
  }

  /** Haze: only around noon is everything crisp. */
  function hazeAmount(ms, lon) {
    const h = solarHour(ms, lon);
    return 0.55 * Math.pow(clamp(Math.abs(h - 12.5) / 5, 0, 1), 1.3);
  }

  /** The whole look at one moment of the ride. */
  function atmosphere(ms, lat, lon, opts) {
    const sun = sunPosition(ms, lat, lon);
    const pal = paletteAt(sun.alt, opts.mood);
    const wx = weatherAt(opts.weather, ms);
    const fog = opts.fogOverride != null ? opts.fogOverride : fogAmount(ms, lat, lon, wx);
    const haze = hazeAmount(ms, lon);
    const cloud = wx && wx.cloud != null ? wx.cloud / 100 : 0.35;
    // Fog takes the light's colour: pink-gold at dawn, pale grey by day.
    const fogColor = toHex(mix(mix(hex(pal.horizon), hex('#c9ced6'), 0.45), hex('#9aa3b2'), sun.alt < -4 ? 0.6 : 0));
    const glowAlt = Math.max(sun.alt, -3);
    return {
      sun, wx, fog, haze, cloud,
      sunDir: sunVector(Math.max(sun.alt, 2), sun.az),
      glowDir: sunVector(glowAlt, sun.az),
      sunColor: hex(pal.sun), sunHex: pal.sun,
      light: pal.light * (1 - 0.35 * fog) * (1 - 0.25 * cloud),
      zenith: pal.zenith, horizon: pal.horizon, fogColor,
      glow: pal.glow * (1 - 0.5 * cloud) * (1 - 0.3 * fog),
      grade: hex(pal.grade), gradeAmt: pal.gradeAmt, bright: pal.bright,
      shadow: 0.42 * smooth(2, 10, sun.alt) * (1 - 0.8 * fog) * (1 - 0.5 * cloud),
      // 0 by day, 1 in full night; lamps come on a little before sunset.
      night: smooth(-1, -8, sun.alt),
      lamps: smooth(3, -3, sun.alt),
    };
  }

  // ---- small WebGL toolkit -----------------------------------------------------

  function program(gl, vs, fs) {
    const make = (type, src) => {
      const s = gl.createShader(type);
      gl.shaderSource(s, src); gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s));
      return s;
    };
    const p = gl.createProgram();
    gl.attachShader(p, make(gl.VERTEX_SHADER, vs));
    gl.attachShader(p, make(gl.FRAGMENT_SHADER, fs));
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p));
    const u = {}, a = {};
    const nu = gl.getProgramParameter(p, gl.ACTIVE_UNIFORMS);
    for (let i = 0; i < nu; i++) { const n = gl.getActiveUniform(p, i).name; u[n] = gl.getUniformLocation(p, n); }
    const na = gl.getProgramParameter(p, gl.ACTIVE_ATTRIBUTES);
    for (let i = 0; i < na; i++) { const n = gl.getActiveAttrib(p, i).name; a[n] = gl.getAttribLocation(p, n); }
    return { p, u, a };
  }

  function mul(a, b) { // 4x4 column-major, doubles
    const o = new Float64Array(16);
    for (let c = 0; c < 4; c++) for (let r = 0; r < 4; r++) {
      o[c * 4 + r] = a[r] * b[c * 4] + a[4 + r] * b[c * 4 + 1] + a[8 + r] * b[c * 4 + 2] + a[12 + r] * b[c * 4 + 3];
    }
    return o;
  }
  function translate(x, y, z) { const m = new Float64Array(16); m[0] = m[5] = m[10] = m[15] = 1; m[12] = x; m[13] = y; m[14] = z; return m; }
  /**
   * 4x4 inverse (column-major) by Gauss-Jordan with partial pivoting. The
   * closed-form cofactor inverse loses everything to cancellation on
   * MapLibre's mercator matrices (entries around 1e6), giving every screen
   * pixel the same view ray.
   */
  function invert(m) {
    const A = [];
    for (let r = 0; r < 4; r++) A.push([m[r], m[4 + r], m[8 + r], m[12 + r], r === 0 ? 1 : 0, r === 1 ? 1 : 0, r === 2 ? 1 : 0, r === 3 ? 1 : 0]);
    for (let c = 0; c < 4; c++) {
      let p = c;
      for (let r = c + 1; r < 4; r++) if (Math.abs(A[r][c]) > Math.abs(A[p][c])) p = r;
      if (!A[p][c]) return null;
      const t = A[c]; A[c] = A[p]; A[p] = t;
      const d = A[c][c];
      for (let k = 0; k < 8; k++) A[c][k] /= d;
      for (let r = 0; r < 4; r++) {
        if (r === c || !A[r][c]) continue;
        const f = A[r][c];
        for (let k = 0; k < 8; k++) A[r][k] -= f * A[c][k];
      }
    }
    const o = new Float64Array(16);
    for (let r = 0; r < 4; r++) for (let c = 0; c < 4; c++) o[c * 4 + r] = A[r][4 + c];
    return o;
  }

  function project(m, x, y, z) {
    const w = m[3] * x + m[7] * y + m[11] * z + m[15];
    return [(m[0] * x + m[4] * y + m[8] * z + m[12]) / w, (m[1] * x + m[5] * y + m[9] * z + m[13]) / w, (m[2] * x + m[6] * y + m[10] * z + m[14]) / w];
  }

  /**
   * Shared frame context: the scene origin in mercator, metres->mercator scale,
   * and per-frame camera/look state set by cinematic.js.
   */
  function makeContext(origin) {
    const mc = maplibregl.MercatorCoordinate.fromLngLat(origin, 0);
    const s = mc.meterInMercatorCoordinateUnits();
    return {
      ox: mc.x, oy: mc.y, s,
      mLat: 110540, mLon: 111320 * Math.cos(origin[1] * D2R), origin,
      /** lon/lat/altitude(m) -> mercator offset from origin (small, float32-safe). */
      rel(lon, lat, alt) {
        const c = maplibregl.MercatorCoordinate.fromLngLat([lon, lat], alt);
        return [c.x - mc.x, c.y - mc.y, c.z];
      },
      local(lon, lat) { return [(lon - origin[0]) * this.mLon, (lat - origin[1]) * this.mLat]; },
      look: null,     // atmosphere() result
      time: 0,        // film seconds
      zoom: 15,
      cam: [0, 0, 1000], // camera in local metres (z = altitude incl. exaggeration)
      base: 'dark',
    };
  }

  /** The matrix taking mercator [0, 1] coordinates (z = altitude) to clip space. */
  function mercatorMatrix(args) {
    return (args.defaultProjectionData && args.defaultProjectionData.mainMatrix) || args.modelViewProjectionMatrix;
  }

  function relMatrix(ctx, mvp) { return new Float32Array(mul(mvp, translate(ctx.ox, ctx.oy, 0))); }

  /** Resets MapLibre's stencil bookkeeping after we've used the stencil buffer. */
  function releaseStencil(map, gl) {
    gl.clearStencil(0);
    gl.stencilMask(0xff);
    gl.clear(gl.STENCIL_BUFFER_BIT);
    const p = map.painter;
    if (p) { p.nextStencilID = 1; p.currentStencilSource = undefined; }
  }

  // ---- water -------------------------------------------------------------------

  const WATER_VS = `
    attribute vec3 a_pos;   // mercator offset from origin
    attribute vec3 a_local; // metres (x east, y north, z up)
    uniform mat4 u_matrix;
    varying vec3 v_local;
    void main() { v_local = a_local; gl_Position = u_matrix * vec4(a_pos, 1.0); }`;
  const WATER_FS = `
    precision highp float;
    varying vec3 v_local;
    uniform vec3 u_cam, u_sun, u_sunColor, u_zenith, u_horizon, u_deep, u_fogColor;
    uniform float u_time, u_fog, u_glint, u_alpha, u_seed;
    uniform vec3 u_silt;
    float h1(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
    float vnoise(vec2 p) {
      vec2 i = floor(p), f = fract(p); f = f * f * (3.0 - 2.0 * f);
      return mix(mix(h1(i), h1(i + vec2(1, 0)), f.x), mix(h1(i + vec2(0, 1)), h1(i + vec2(1, 1)), f.x), f.y);
    }
    float fbm(vec2 p) { float s = 0.0, a = 0.5; for (int i = 0; i < 4; i++) { s += a * vnoise(p); p = p * 2.07 + 1.3; a *= 0.5; } return s; }
    vec2 rot(vec2 v, float a) { float c = cos(a), s = sin(a); return vec2(c * v.x - s * v.y, s * v.x + c * v.y); }
    vec2 wave(vec2 p, vec2 d, float len, float amp, float speed) {
      float k = 6.2831853 / len;
      float ph = k * dot(d, p) - speed * k * u_time;
      return d * (amp * k * cos(ph));
    }
    void main() {
      vec2 p = v_local.xy;
      float a0 = u_seed * 6.2831853;
      // Calm slicks and choppy patches, drifting slowly: no two stretches look alike.
      float calm = fbm(p * 0.011 + vec2(u_seed * 37.0, u_time * 0.01));
      vec2 g = wave(p, rot(normalize(vec2(0.8, 0.6)), a0), 23.0, 0.35, 1.6)
             + wave(p, rot(normalize(vec2(-0.4, 0.9)), a0), 14.0, 0.22, 1.2)
             + wave(p, rot(normalize(vec2(0.95, -0.3)), a0), 8.5, 0.12, 0.9)
             + wave(p, rot(normalize(vec2(-0.7, -0.7)), a0), 41.0, 0.5, 2.1);
      g *= mix(0.35, 1.35, smoothstep(0.3, 0.7, calm));
      g += (vec2(fbm(p * 0.09 + u_time * 0.05), fbm(p * 0.09 - u_time * 0.04 + 9.0)) - 0.5) * 0.25;
      vec3 n = normalize(vec3(-g, 1.0));
      vec3 v = normalize(u_cam - v_local);
      float fres = 0.04 + 0.96 * pow(1.0 - max(dot(n, v), 0.0), 5.0);
      vec3 r = reflect(-v, n);
      vec3 sky = mix(u_horizon, u_zenith, clamp(r.z * 1.6, 0.0, 1.0));
      float sd = max(dot(r, u_sun), 0.0);
      float spec = pow(sd, 400.0) * 7.0 + pow(sd, 40.0) * 0.35;
      // Body colour wanders between clear deep water and silty / weedy green.
      float murk = smoothstep(0.35, 0.75, fbm(p * 0.006 + u_seed * 91.0));
      vec3 deep = mix(u_deep, u_silt, murk * 0.85) * (0.85 + 0.3 * fbm(p * 0.03 + 5.0));
      vec3 col = mix(deep, sky, clamp(fres * 1.2, 0.0, 1.0)) + u_sunColor * spec * u_glint;
      float dist = length(u_cam - v_local);
      col = mix(col, u_fogColor, u_fog * smoothstep(300.0, 5000.0, dist));
      gl_FragColor = vec4(col * u_alpha, u_alpha);
    }`;

  /**
   * Water bodies as a 3D layer. Polygons are drawn with the stencil trick
   * (triangle fans flip a stencil bit; what ends up odd is inside), so lakes
   * with islands work without triangulating. Lakes are flat at the lowest
   * shore height; rivers follow the ground.
   */
  function waterLayer(ctx, polygons, elevAt, exaggeration, rivers, seed) {
    let gl, prog, buf, count = 0, lakeCount = 0, map;
    rivers = rivers || [];
    const runs = []; // [first, count] per ring
    function build() {
      const data = [];
      for (const poly of polygons) {
        const flat = poly.cls !== 'river';
        let level = Infinity;
        if (flat) for (const r of poly.rings) for (const p of r) level = Math.min(level, elevAt(p[0], p[1]));
        for (const ring of poly.rings) {
          if (ring.length < 3) continue;
          const start = data.length / 6;
          const vert = (p) => {
            const alt = (flat ? level : elevAt(p[0], p[1])) * exaggeration + 1.5;
            const m = ctx.rel(p[0], p[1], alt), l = ctx.local(p[0], p[1]);
            data.push(m[0], m[1], m[2], l[0], l[1], alt);
          };
          for (let i = 1; i + 1 < ring.length; i++) { vert(ring[0]); vert(ring[i]); vert(ring[i + 1]); }
          runs.push([start, data.length / 6 - start]);
        }
      }
      lakeCount = data.length / 6;
      // Rivers: each centre line becomes a band of fixed width with round
      // joins and ends, flat across (at the higher of centre and banks, so it
      // covers both sides), triangulated directly. Overlaps are fine: the
      // stencil pass for rivers sets, it doesn't flip.
      for (const rv of rivers) {
        const pts = rv.coords.map(([lon, lat]) => {
          const l = ctx.local(lon, lat);
          return { lon, lat, x: l[0], y: l[1] };
        });
        if (pts.length < 2) continue;
        const hw = rv.w / 2;
        for (let i = 0; i < pts.length; i++) {
          const a = pts[Math.max(0, i - 1)], b = pts[Math.min(pts.length - 1, i + 1)];
          let dx = b.x - a.x, dy = b.y - a.y; const L = Math.hypot(dx, dy) || 1; dx /= L; dy /= L;
          const p = pts[i]; p.nx = -dy; p.ny = dx;
          const side = (k) => elevAt(p.lon + p.nx * hw * k / ctx.mLon, p.lat + p.ny * hw * k / ctx.mLat);
          const c = elevAt(p.lon, p.lat);
          p.alt = Math.max(c, (side(1) + side(-1)) / 2) * exaggeration + 1.2;
        }
        const vert = (x, y, alt) => {
          const lon = ctx.origin[0] + x / ctx.mLon, lat = ctx.origin[1] + y / ctx.mLat;
          const m = ctx.rel(lon, lat, alt);
          data.push(m[0], m[1], m[2], x, y, alt);
        };
        for (let i = 1; i < pts.length; i++) {
          const a = pts[i - 1], b = pts[i];
          const al = [a.x + a.nx * hw, a.y + a.ny * hw], ar = [a.x - a.nx * hw, a.y - a.ny * hw];
          const bl = [b.x + b.nx * hw, b.y + b.ny * hw], br = [b.x - b.nx * hw, b.y - b.ny * hw];
          vert(al[0], al[1], a.alt); vert(ar[0], ar[1], a.alt); vert(bl[0], bl[1], b.alt);
          vert(ar[0], ar[1], a.alt); vert(br[0], br[1], b.alt); vert(bl[0], bl[1], b.alt);
        }
        for (const p of pts) {          // round joins and ends
          const SEG = 10;
          for (let k = 0; k < SEG; k++) {
            const t0 = k / SEG * Math.PI * 2, t1 = (k + 1) / SEG * Math.PI * 2;
            vert(p.x, p.y, p.alt);
            vert(p.x + Math.cos(t0) * hw, p.y + Math.sin(t0) * hw, p.alt);
            vert(p.x + Math.cos(t1) * hw, p.y + Math.sin(t1) * hw, p.alt);
          }
        }
      }
      count = data.length / 6;
      gl.bindBuffer(gl.ARRAY_BUFFER, buf);
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(data), gl.STATIC_DRAW);
    }
    return {
      id: 'water-fx', type: 'custom', renderingMode: '3d',
      onAdd(m, g) { map = m; gl = g; prog = program(gl, WATER_VS, WATER_FS); buf = gl.createBuffer(); build(); },
      render(g, args) {
        const look = ctx.look;
        if (!count || !look) return;
        gl.useProgram(prog.p);
        gl.bindBuffer(gl.ARRAY_BUFFER, buf);
        gl.enableVertexAttribArray(prog.a.a_pos);
        gl.vertexAttribPointer(prog.a.a_pos, 3, gl.FLOAT, false, 24, 0);
        gl.enableVertexAttribArray(prog.a.a_local);
        gl.vertexAttribPointer(prog.a.a_local, 3, gl.FLOAT, false, 24, 12);
        gl.uniformMatrix4fv(prog.u.u_matrix, false, relMatrix(ctx, mercatorMatrix(args)));
        gl.uniform3fv(prog.u.u_cam, ctx.cam);
        gl.uniform3fv(prog.u.u_sun, look.sunDir);
        gl.uniform3fv(prog.u.u_sunColor, look.sunColor);
        const dim = ctx.base === 'dark' ? 0.55 : 1.0;
        gl.uniform3fv(prog.u.u_zenith, scale(hex(look.zenith), dim));
        gl.uniform3fv(prog.u.u_horizon, scale(hex(look.horizon), dim));
        gl.uniform3fv(prog.u.u_deep, ctx.base === 'dark' ? [0.03, 0.06, 0.09] : [0.05, 0.13, 0.17]);
        gl.uniform3fv(prog.u.u_silt, ctx.base === 'dark' ? [0.05, 0.07, 0.05] : [0.16, 0.19, 0.12]);
        gl.uniform1f(prog.u.u_seed, ((seed >>> 0) % 1000) / 1000);
        gl.uniform3fv(prog.u.u_fogColor, hex(look.fogColor));
        gl.uniform1f(prog.u.u_time, ctx.time);
        gl.uniform1f(prog.u.u_fog, look.fog);
        gl.uniform1f(prog.u.u_glint, look.sun.alt > -1 ? 1.0 - 0.6 * look.cloud : 0.0);
        gl.uniform1f(prog.u.u_alpha, 0.93);

        // Pass 1: flip stencil bit 0 for every fan triangle (no colour, no depth).
        gl.enable(gl.STENCIL_TEST);
        gl.clearStencil(0); gl.stencilMask(0xff); gl.clear(gl.STENCIL_BUFFER_BIT);
        gl.colorMask(false, false, false, false);
        gl.disable(gl.DEPTH_TEST);
        gl.depthMask(false);
        gl.disable(gl.CULL_FACE);
        gl.stencilMask(0x01);
        gl.stencilFunc(gl.ALWAYS, 0, 0x01);
        gl.stencilOp(gl.KEEP, gl.KEEP, gl.INVERT);
        if (lakeCount) gl.drawArrays(gl.TRIANGLES, 0, lakeCount);
        if (count > lakeCount) {      // rivers: union, so overlapping bands never cancel
          gl.stencilFunc(gl.ALWAYS, 1, 0x01);
          gl.stencilOp(gl.KEEP, gl.KEEP, gl.REPLACE);
          gl.drawArrays(gl.TRIANGLES, lakeCount, count - lakeCount);
        }

        // Pass 2: shade where the bit is set and the ground doesn't hide it.
        gl.colorMask(true, true, true, true);
        gl.enable(gl.DEPTH_TEST);
        gl.depthFunc(gl.LEQUAL);
        gl.stencilFunc(gl.NOTEQUAL, 0, 0x01);
        gl.stencilOp(gl.ZERO, gl.ZERO, gl.ZERO);
        gl.enable(gl.BLEND);
        gl.blendFuncSeparate(gl.ONE, gl.ONE_MINUS_SRC_ALPHA, gl.ZERO, gl.ONE);
        gl.drawArrays(gl.TRIANGLES, 0, count);

        gl.disable(gl.STENCIL_TEST);
        releaseStencil(map, gl);
      },
    };
  }

  // ---- clouds ------------------------------------------------------------------

  const CLOUD_VS = `
    attribute vec3 a_center; // mercator offset
    attribute vec2 a_corner;
    attribute vec3 a_info;   // radius (mercator units), seed, cluster light bias
    uniform mat4 u_matrix;
    uniform vec2 u_view;
    uniform vec3 u_drift;    // mercator offset added (wind)
    varying vec2 v_uv;
    varying vec2 v_info;
    varying float v_depthFade;
    void main() {
      vec3 c = a_center + u_drift;
      vec4 cc = u_matrix * vec4(c, 1.0);
      vec4 ce = u_matrix * vec4(c + vec3(a_info.x, 0.0, 0.0), 1.0);
      vec4 cn = u_matrix * vec4(c + vec3(0.0, a_info.x, 0.0), 1.0);
      vec2 sc = cc.xy / cc.w * u_view * 0.5;
      float px = max(length(ce.xy / ce.w * u_view * 0.5 - sc), length(cn.xy / cn.w * u_view * 0.5 - sc));
      vec2 off = a_corner * px / (u_view * 0.5);
      gl_Position = vec4(cc.xy + off * cc.w, cc.z, cc.w);
      v_uv = a_corner;
      v_info = a_info.yz;
      v_depthFade = cc.w;
    }`;
  const CLOUD_FS = `
    precision highp float;
    varying vec2 v_uv;
    varying vec2 v_info;
    varying float v_depthFade;
    uniform vec3 u_lit, u_shade;
    uniform float u_opacity;
    float h(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
    float noise(vec2 p) {
      vec2 i = floor(p), f = fract(p); f = f * f * (3.0 - 2.0 * f);
      return mix(mix(h(i), h(i + vec2(1, 0)), f.x), mix(h(i + vec2(0, 1)), h(i + vec2(1, 1)), f.x), f.y);
    }
    float fbm(vec2 p) { float s = 0.0, a = 0.5; for (int i = 0; i < 4; i++) { s += a * noise(p); p *= 2.03; a *= 0.5; } return s; }
    void main() {
      float d = length(v_uv);
      if (d > 1.0) discard;
      float n = fbm(v_uv * 1.8 + v_info.x * 17.0);
      float a = smoothstep(1.0, 0.25, d + (n - 0.5) * 0.7);
      float lit = clamp(0.45 + 0.45 * v_uv.y + (n - 0.5) * 0.5 + v_info.y, 0.0, 1.0);
      vec3 col = mix(u_shade, u_lit, lit);
      float alpha = a * u_opacity;
      gl_FragColor = vec4(col * alpha, alpha);
    }`;

  /**
   * Clouds: clusters of soft puffs, more of them over high ground, floating a
   * few hundred metres above the hills. They fade in as the camera pulls back
   * (and fade out near the camera so it never flies through one).
   */
  function cloudLayer(ctx, area, elevAt, exaggeration, cover, seed) {
    let gl, prog, buf, ibuf, n = 0;
    let rnd = seed >>> 0 || 1;
    const rand = () => { rnd = (rnd * 1664525 + 1013904223) >>> 0; return rnd / 4294967296; };
    function build() {
      const [w, s, e, nn] = area;
      let eMin = Infinity, eMax = -Infinity;
      for (let i = 0; i < 64; i++) {
        const v = elevAt(lerp(w, e, (i % 8 + 0.5) / 8), lerp(s, nn, (Math.floor(i / 8) + 0.5) / 8));
        eMin = Math.min(eMin, v); eMax = Math.max(eMax, v);
      }
      const relief = Math.max(1, eMax - eMin);
      const hilly = relief > 80;
      const clusters = Math.round(6 + clamp(cover, 0, 1) * 34 + (hilly ? 8 : 0));
      const verts = [], idx = [];
      let tries = 0, made = 0;
      while (made < clusters && tries++ < clusters * 40) {
        const lon = lerp(w, e, rand()), lat = lerp(s, nn, rand());
        const el = elevAt(lon, lat);
        const weight = hilly ? 0.15 + 0.85 * Math.pow((el - eMin) / relief, 1.5) : 1;
        if (rand() > weight) continue;
        made++;
        const base = el * exaggeration + 260 + rand() * 380;
        const puffs = 5 + Math.floor(rand() * 5);
        const bias = (rand() - 0.5) * 0.2;
        for (let k = 0; k < puffs; k++) {
          const dx = (rand() - 0.5) * 520, dy = (rand() - 0.5) * 520, dz = (rand() - 0.5) * 70;
          const plon = lon + dx / ctx.mLon, plat = lat + dy / ctx.mLat;
          const c = ctx.rel(plon, plat, base + dz);
          const r = (110 + rand() * 150) * ctx.s;
          const sd = rand();
          const v0 = verts.length / 8;
          for (const [cx, cy] of [[-1, -1], [1, -1], [1, 1], [-1, 1]]) verts.push(c[0], c[1], c[2], cx, cy, r, sd, bias);
          idx.push(v0, v0 + 1, v0 + 2, v0, v0 + 2, v0 + 3);
        }
      }
      n = idx.length;
      gl.bindBuffer(gl.ARRAY_BUFFER, buf);
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(verts), gl.STATIC_DRAW);
      gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, ibuf);
      gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, new Uint16Array(idx), gl.STATIC_DRAW);
      return made;
    }
    const windAngle = rand() * Math.PI * 2;
    return {
      id: 'clouds-fx', type: 'custom', renderingMode: '3d',
      clusters: 0,
      onAdd(m, g) { gl = g; prog = program(gl, CLOUD_VS, CLOUD_FS); buf = gl.createBuffer(); ibuf = gl.createBuffer(); this.clusters = build(); },
      render(g, args) {
        const look = ctx.look;
        const vis = smooth(16.0, 14.3, ctx.zoom);
        if (!n || !look || vis <= 0.01) return;
        gl.useProgram(prog.p);
        gl.bindBuffer(gl.ARRAY_BUFFER, buf);
        gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, ibuf);
        gl.enableVertexAttribArray(prog.a.a_center);
        gl.vertexAttribPointer(prog.a.a_center, 3, gl.FLOAT, false, 32, 0);
        gl.enableVertexAttribArray(prog.a.a_corner);
        gl.vertexAttribPointer(prog.a.a_corner, 2, gl.FLOAT, false, 32, 12);
        gl.enableVertexAttribArray(prog.a.a_info);
        gl.vertexAttribPointer(prog.a.a_info, 3, gl.FLOAT, false, 32, 20);
        gl.uniformMatrix4fv(prog.u.u_matrix, false, relMatrix(ctx, mercatorMatrix(args)));
        gl.uniform2f(prog.u.u_view, gl.drawingBufferWidth, gl.drawingBufferHeight);
        const drift = 7 * ctx.time * ctx.s; // 7 m per film second
        gl.uniform3f(prog.u.u_drift, Math.cos(windAngle) * drift, Math.sin(windAngle) * drift, 0);
        const sunLit = mix(hex('#e9edf3'), look.sunColor, 0.55);
        const dim = ctx.base === 'dark' ? 0.6 : 1.0;
        gl.uniform3fv(prog.u.u_lit, scale(sunLit, (0.55 + 0.45 * look.bright) * dim));
        gl.uniform3fv(prog.u.u_shade, scale(mix(hex(look.zenith), hex('#8a93a3'), 0.5), 0.75 * dim));
        gl.uniform1f(prog.u.u_opacity, 0.8 * vis);
        gl.enable(gl.DEPTH_TEST);
        gl.depthFunc(gl.LEQUAL);
        gl.depthMask(false);
        gl.disable(gl.CULL_FACE);
        gl.enable(gl.BLEND);
        gl.blendFuncSeparate(gl.ONE, gl.ONE_MINUS_SRC_ALPHA, gl.ZERO, gl.ONE);
        gl.drawElements(gl.TRIANGLES, n, gl.UNSIGNED_SHORT, 0);
      },
    };
  }

  // ---- traffic ---------------------------------------------------------------------

  const CAR_VS = `
    attribute vec3 a_center;  // mercator offset
    attribute vec2 a_corner;
    attribute vec4 a_color;   // rgb, intensity
    attribute float a_size;   // radius, mercator units
    uniform mat4 u_matrix;
    uniform vec2 u_view;
    varying vec2 v_uv;
    varying vec4 v_color;
    void main() {
      vec4 cc = u_matrix * vec4(a_center, 1.0);
      vec4 ce = u_matrix * vec4(a_center + vec3(a_size, 0.0, 0.0), 1.0);
      vec4 cn = u_matrix * vec4(a_center + vec3(0.0, a_size, 0.0), 1.0);
      vec2 sc = cc.xy / cc.w * u_view * 0.5;
      float px = max(max(length(ce.xy / ce.w * u_view * 0.5 - sc), length(cn.xy / cn.w * u_view * 0.5 - sc)), 1.2);
      gl_Position = vec4(cc.xy + a_corner * px / (u_view * 0.5) * cc.w, cc.z, cc.w);
      v_uv = a_corner;
      v_color = a_color;
    }`;
  const CAR_FS = `
    precision mediump float;
    varying vec2 v_uv;
    varying vec4 v_color;
    uniform int u_glow;
    void main() {
      float d = length(v_uv);
      if (d > 1.0) discard;
      if (u_glow == 1) {
        float g = exp(-d * d * 5.0) + 0.6 * smoothstep(0.35, 0.0, d);
        gl_FragColor = vec4(v_color.rgb * g * v_color.a, 0.0);
      } else {
        float a = smoothstep(1.0, 0.7, d) * v_color.a;
        gl_FragColor = vec4(v_color.rgb * a, a);
      }
    }`;

  // Through-traffic pace by road class (share of main-road speed).
  const SPEED_BY_CLASS = { motorway: 1.15, trunk: 1.05, primary: 1, secondary: 0.85, tertiary: 0.65, minor: 0.45 };

  /**
   * Traffic: dots driving along the roads near the route, in their lane
   * (keeping left or right by country). Headlights glow when a vehicle comes
   * towards the camera, red tail lights when it drives away; lights are faint
   * by day and bright at night. Positions come from film time, so renders
   * repeat exactly.
   */
  function trafficLayer(ctx, roads, elevAt, exaggeration, keepLeft, seed, junctions) {
    let gl, prog, buf, ibuf, cap = 0;
    let rnd = (seed >>> 0) || 7;
    const rand = () => { rnd = (rnd * 1664525 + 1013904223) >>> 0; return rnd / 4294967296; };
    const lanes = [];
    const cars = [];
    const BODY = [[0.16, 0.17, 0.2], [0.55, 0.56, 0.6], [0.75, 0.75, 0.78], [0.42, 0.1, 0.1], [0.12, 0.2, 0.36], [0.85, 0.85, 0.82]];
    for (const r of roads) {
      const xs = [], ys = [], zs = [], cum = [0];
      for (const [lon, lat] of r.coords) {
        const l = ctx.local(lon, lat);
        xs.push(l[0]); ys.push(l[1]); zs.push(elevAt(lon, lat) * exaggeration + 1.2);
      }
      for (let i = 1; i < xs.length; i++) cum.push(cum[i - 1] + Math.hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]));
      const len = cum[cum.length - 1];
      if (len < 30) continue;
      const dirs = r.oneway === 0 ? [1, -1] : [r.oneway === -1 ? -1 : 1];
      const pace = SPEED_BY_CLASS[r.cls] || 0.6;
      lanes.push({ xs, ys, zs, cum, len, two: r.oneway === 0, dirs, pace, perKm: r.perKm, js: [] });
    }

    // Junctions: which lanes pass through each one, and where along them.
    const jcell = 25, jgrid = new Map();
    (junctions || []).forEach((j, i) => {
      const l = ctx.local(j.lon, j.lat); j.x = l[0]; j.y = l[1];
      const key = Math.floor(j.x / jcell) * 100003 + Math.floor(j.y / jcell);
      if (!jgrid.has(key)) jgrid.set(key, []);
      jgrid.get(key).push(i);
    });
    lanes.forEach(L => {
      const seen = new Set();
      for (let v = 0; v < L.xs.length; v++) {
        const cx = Math.floor(L.xs[v] / jcell), cy = Math.floor(L.ys[v] / jcell);
        for (let a = -1; a <= 1; a++) for (let b = -1; b <= 1; b++) {
          for (const ji of jgrid.get((cx + a) * 100003 + cy + b) || []) {
            const j = junctions[ji];
            if (seen.has(ji) || Math.hypot(j.x - L.xs[v], j.y - L.ys[v]) > 10) continue;
            seen.add(ji);
            L.js.push({ s: L.cum[v], q: j.q });
          }
        }
      }
    });

    // Through traffic: busiest near junctions, thinning out between them.
    const queued = [];
    lanes.forEach((L, lane) => {
      for (const dir of L.dirs) {
        const n = Math.round(L.len / 1000 * L.perKm + rand() * 0.8);
        for (let k = 0; k < n; k++) {
          const s0 = rand() * L.len;
          let dj = Infinity;
          for (const j of L.js) dj = Math.min(dj, Math.abs(j.s - s0));
          const keep = L.js.length ? 0.3 + 0.7 * Math.exp(-dj / 150) : 0.55;
          if (rand() > keep) continue;
          cars.push({ lane, dir, s0, v: (22 + rand() * 30) * L.pace, body: BODY[Math.floor(rand() * BODY.length)] });
        }
        // Queues: cars bunched up on the approach to each junction, fewer the further back.
        for (const j of L.js) {
          const nq = Math.round(j.q * (0.5 + 0.8 * rand()));
          for (let k = 0; k < nq; k++) {
            const back = Math.min(140, 6 + -Math.log(1 - rand() * 0.95) * 26);
            const s0 = j.s - dir * back;
            if (s0 < 0 || s0 > L.len) continue;
            queued.push({ lane, dir, s0, v: 0.4 + rand() * 2.4, body: BODY[Math.floor(rand() * BODY.length)] });
          }
        }
      }
    });
    // Keep it light for phones: queues first, then an even subset of the rest.
    const MAX = 800;
    const q = queued.length > MAX / 2 ? Array.from({ length: MAX / 2 }, (_, i) => queued[Math.floor(i * queued.length / (MAX / 2))]) : queued;
    const room = MAX - q.length;
    const list = q.concat(cars.length > room ? Array.from({ length: room }, (_, i) => cars[Math.floor(i * cars.length / room)]) : cars);
    const SPRITES = 5; // body + 2 front + 2 rear
    const verts = new Float32Array(list.length * SPRITES * 4 * 10);

    function place(c, t, out) {
      const L = lanes[c.lane];
      let s = (c.s0 + c.dir * c.v * t) % L.len; if (s < 0) s += L.len;
      let lo = 0, hi = L.cum.length - 1;
      while (hi - lo > 1) { const mid = (lo + hi) >> 1; if (L.cum[mid] <= s) lo = mid; else hi = mid; }
      const seg = L.cum[hi] - L.cum[lo] || 1, u = (s - L.cum[lo]) / seg;
      let hx = (L.xs[hi] - L.xs[lo]) / seg * c.dir, hy = (L.ys[hi] - L.ys[lo]) / seg * c.dir;
      const side = L.two ? (keepLeft ? 1 : -1) * 1.9 : 0; // left of heading is (-hy, hx)
      out.x = L.xs[lo] + (L.xs[hi] - L.xs[lo]) * u - hy * side;
      out.y = L.ys[lo] + (L.ys[hi] - L.ys[lo]) * u + hx * side;
      out.z = L.zs[lo] + (L.zs[hi] - L.zs[lo]) * u;
      out.hx = hx; out.hy = hy;
    }

    return {
      id: 'traffic-fx', type: 'custom', renderingMode: '3d',
      count: list.length,
      onAdd(m, g) {
        gl = g; prog = program(gl, CAR_VS, CAR_FS); buf = gl.createBuffer(); ibuf = gl.createBuffer();
        const quads = list.length * SPRITES, idx = new Uint16Array(quads * 6);
        for (let q = 0; q < quads; q++) idx.set([q * 4, q * 4 + 1, q * 4 + 2, q * 4, q * 4 + 2, q * 4 + 3], q * 6);
        gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, ibuf);
        gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, idx, gl.STATIC_DRAW);
        cap = quads;
      },
      render(g, args) {
        const look = ctx.look;
        if (!list.length || !look || ctx.zoom < 13.2) return;
        const fade = smooth(13.2, 14.5, ctx.zoom);
        const lamp = 0.18 + 0.82 * look.lamps;
        const p = {}, s = ctx.s;
        let o = 0;
        const put = (x, y, z, r, rgb, a) => {
          const cx = x * s, cy = -y * s, cz = z * s, rr = r * s;
          for (const [qx, qy] of [[-1, -1], [1, -1], [1, 1], [-1, 1]]) {
            verts[o++] = cx; verts[o++] = cy; verts[o++] = cz; verts[o++] = qx; verts[o++] = qy;
            verts[o++] = rgb[0]; verts[o++] = rgb[1]; verts[o++] = rgb[2]; verts[o++] = a; verts[o++] = rr;
          }
        };
        // Bodies first (alpha), then all lights (additive).
        for (const c of list) {
          place(c, ctx.time, p);
          put(p.x, p.y, p.z + 0.4, 2.1, c.body, 0.95 * fade);
        }
        const bodies = o / 40;
        for (const c of list) {
          place(c, ctx.time, p);
          const vx = ctx.cam[0] - p.x, vy = ctx.cam[1] - p.y, vl = Math.hypot(vx, vy) || 1;
          const facing = (p.hx * vx + p.hy * vy) / vl;   // +1 coming at us, -1 driving away
          const head = smooth(-0.15, 0.5, facing) * lamp * fade, tail = smooth(0.15, -0.5, facing) * lamp * fade;
          const sx = -p.hy * 0.75, sy = p.hx * 0.75;
          for (const k of [1, -1]) {
            put(p.x + p.hx * 2.3 + sx * k, p.y + p.hy * 2.3 + sy * k, p.z + 0.7, 6.0, [1.0, 0.93, 0.78], 1.0 * head);
            put(p.x - p.hx * 2.3 + sx * k, p.y - p.hy * 2.3 + sy * k, p.z + 0.7, 4.2, [1.0, 0.12, 0.08], 1.0 * tail);
          }
        }
        const lightsN = o / 40 - bodies;
        gl.useProgram(prog.p);
        gl.bindBuffer(gl.ARRAY_BUFFER, buf);
        gl.bufferData(gl.ARRAY_BUFFER, verts.subarray(0, o), gl.DYNAMIC_DRAW);
        gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, ibuf);
        const st = 40;
        gl.enableVertexAttribArray(prog.a.a_center); gl.vertexAttribPointer(prog.a.a_center, 3, gl.FLOAT, false, st, 0);
        gl.enableVertexAttribArray(prog.a.a_corner); gl.vertexAttribPointer(prog.a.a_corner, 2, gl.FLOAT, false, st, 12);
        gl.enableVertexAttribArray(prog.a.a_color); gl.vertexAttribPointer(prog.a.a_color, 4, gl.FLOAT, false, st, 20);
        gl.enableVertexAttribArray(prog.a.a_size); gl.vertexAttribPointer(prog.a.a_size, 1, gl.FLOAT, false, st, 36);
        gl.uniformMatrix4fv(prog.u.u_matrix, false, relMatrix(ctx, mercatorMatrix(args)));
        gl.uniform2f(prog.u.u_view, gl.drawingBufferWidth, gl.drawingBufferHeight);
        gl.enable(gl.DEPTH_TEST); gl.depthFunc(gl.LEQUAL); gl.depthMask(false);
        gl.disable(gl.CULL_FACE); gl.disable(gl.STENCIL_TEST);
        gl.enable(gl.BLEND);
        gl.uniform1i(prog.u.u_glow, 0);
        gl.blendFuncSeparate(gl.ONE, gl.ONE_MINUS_SRC_ALPHA, gl.ZERO, gl.ONE);
        gl.drawElements(gl.TRIANGLES, bodies * 6, gl.UNSIGNED_SHORT, 0);
        gl.uniform1i(prog.u.u_glow, 1);
        gl.blendFuncSeparate(gl.ONE, gl.ONE, gl.ZERO, gl.ONE);
        gl.drawElements(gl.TRIANGLES, lightsN * 6, gl.UNSIGNED_SHORT, bodies * 6 * 2);
        void cap;
      },
    };
  }

  // ---- final pass: sun glow, distance fog, colour grade ------------------------

  const POST_VS = `
    attribute vec2 a_ndc;
    attribute vec3 a_ray;
    varying vec3 v_ray;
    varying vec2 v_ndc;
    uniform float u_far;
    void main() { v_ray = a_ray; v_ndc = a_ndc; gl_Position = vec4(a_ndc, u_far, 1.0); }`;
  const POST_FS = `
    precision highp float;
    varying vec3 v_ray;
    varying vec2 v_ndc;
    uniform int u_mode;
    uniform vec3 u_glowDir, u_glowColor, u_fogColor, u_grade;
    uniform float u_glow, u_fog, u_gradeAmt, u_bright, u_vignette;
    uniform vec3 u_sunDir, u_sunCol, u_cloudLit, u_cloudShade, u_skyTop, u_skyLow, u_haze;
    uniform float u_hazeAmt;
    uniform float u_sunAmt, u_stars, u_cover, u_time, u_seed, u_horizonFade;
    uniform vec2 u_wind;
    float sh(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
    float sn(vec2 p) {
      vec2 i = floor(p), f = fract(p); f = f * f * (3.0 - 2.0 * f);
      return mix(mix(sh(i), sh(i + vec2(1, 0)), f.x), mix(sh(i + vec2(0, 1)), sh(i + vec2(1, 1)), f.x), f.y);
    }
    float sfbm(vec2 p) { float s = 0.0, a = 0.5; for (int i = 0; i < 5; i++) { s += a * sn(p); p = p * 2.02 + 3.7; a *= 0.5; } return s; }
    void main() {
      vec3 r = normalize(v_ray);
      if (u_mode == 3) {           // the sky itself: stars, sun disc, drifting clouds (only where nothing is in front)
        // Opaque sky gradient first. It also fills the strip MapLibre leaves
        // between its sky and raised (exaggerated) terrain at the horizon.
        float up = smoothstep(-0.02, 0.42, r.z);
        vec3 base = mix(u_skyLow, u_skyTop, up);
        base = mix(base, u_haze, u_hazeAmt * (1.0 - smoothstep(-0.02, 0.07, r.z)));
        vec3 col = vec3(0.0);
        // Stars: a fixed random field on the sky dome, twinkling, gone near the horizon haze.
        if (u_stars > 0.005) {
          vec2 sp = vec2(atan(r.y, r.x) * 95.0, asin(r.z) * 95.0);
          vec2 cell = floor(sp), f = fract(sp);
          float h = sh(cell + u_seed);
          if (h > 0.955) {
            vec2 c = vec2(sh(cell + 3.1), sh(cell + 7.7)) * 0.6 + 0.2;
            float d = length(f - c);
            float tw = 0.65 + 0.35 * sin(u_time * (1.5 + 4.0 * sh(cell + 2.3)) + h * 50.0);
            float mag = pow(sh(cell + 1.3), 3.0);
            col += vec3(0.85 + 0.15 * sh(cell + 9.1), 0.9, 1.0) * smoothstep(0.1 + 0.1 * mag, 0.0, d) * (0.7 + 1.8 * mag) * tw;
          }
          col *= u_stars * smoothstep(0.004, 0.05, r.z);
        }
        // Sun disc with a soft corona.
        float sd = dot(r, u_sunDir);
        col += u_sunCol * (smoothstep(0.99993, 0.99997, sd) * 2.2 + pow(max(sd, 0.0), 900.0) * 0.8) * u_sunAmt;
        // Clouds on a sky plane, drifting with the wind; thinner toward the horizon.
        vec2 cp = r.xy / max(r.z, 0.045) * 0.55 + u_wind * u_time + u_seed * 13.0;
        float n = sfbm(cp);
        float th = 0.62 - 0.36 * u_cover;
        float a = smoothstep(th, th + 0.2, n) * smoothstep(0.045, 0.11, r.z) * (0.45 + 0.55 * u_cover);
        float lit = clamp(0.35 + (n - th) * 1.8 + 0.5 * max(sd, 0.0), 0.0, 1.0);
        vec3 cc = mix(u_cloudShade, u_cloudLit, lit) + u_sunCol * pow(max(sd, 0.0), 10.0) * 0.6 * u_sunAmt;
        a *= u_horizonFade;
        gl_FragColor = vec4((base + col) * (1.0 - a) + cc * a, 1.0);
      } else if (u_mode == 0) {           // distance fog / haze veil (alpha blend)
        float a = u_fog * smoothstep(-0.75, -0.02, r.z);
        gl_FragColor = vec4(u_fogColor * a, a);
      } else if (u_mode == 1) {    // colour grade + vignette (multiply)
        vec3 g = mix(vec3(1.0), u_grade, u_gradeAmt) * u_bright;
        float vig = 1.0 - u_vignette * smoothstep(0.55, 1.45, length(v_ndc * vec2(0.9, 1.0)));
        gl_FragColor = vec4(g * vig, 1.0);
      } else {                     // sun glow (additive), strongest along the horizon
        float s = max(dot(r, u_glowDir), 0.0);
        float horizon = 1.0 - smoothstep(0.0, 0.45, abs(r.z - u_glowDir.z * 0.5));
        float g = pow(s, 40.0) * 0.22 + pow(s, 260.0) * 0.45 + pow(s, 6.0) * 0.07 * horizon;
        gl_FragColor = vec4(u_glowColor * g * u_glow, 0.0);
      }
    }`;

  function postLayer(ctx) {
    let gl, prog, buf;
    const data = new Float32Array(4 * 5);
    return {
      id: 'post-fx', type: 'custom', renderingMode: '3d',
      onAdd(m, g) { gl = g; prog = program(gl, POST_VS, POST_FS); buf = gl.createBuffer(); },
      render(g, args) {
        const look = ctx.look;
        if (!look) return;
        const inv = invert(mercatorMatrix(args));
        if (!inv) return;
        const corners = [[-1, -1], [1, -1], [-1, 1], [1, 1]];
        corners.forEach(([x, y], i) => {
          const a = project(inv, x, y, -1), b = project(inv, x, y, 0.5);
          // mercator y grows south; flip to north-up.
          data.set([x, y, b[0] - a[0], -(b[1] - a[1]), b[2] - a[2]], i * 5);
        });
        gl.useProgram(prog.p);
        gl.bindBuffer(gl.ARRAY_BUFFER, buf);
        gl.bufferData(gl.ARRAY_BUFFER, data, gl.DYNAMIC_DRAW);
        gl.enableVertexAttribArray(prog.a.a_ndc);
        gl.vertexAttribPointer(prog.a.a_ndc, 2, gl.FLOAT, false, 20, 0);
        gl.enableVertexAttribArray(prog.a.a_ray);
        gl.vertexAttribPointer(prog.a.a_ray, 3, gl.FLOAT, false, 20, 8);
        gl.disable(gl.STENCIL_TEST);
        gl.disable(gl.CULL_FACE);
        gl.enable(gl.BLEND);
        const zo = clamp((16.6 - ctx.zoom) / 3.0, 0, 1);

        // Sky: drawn on the far plane, so terrain, buildings and trees in front hide it.
        gl.enable(gl.DEPTH_TEST);
        gl.depthFunc(gl.LEQUAL);
        gl.depthMask(false);
        gl.uniform1f(prog.u.u_far, 0.999999);
        gl.uniform1i(prog.u.u_mode, 3);
        const sunTrue = sunVector(look.sun.alt, look.sun.az);
        gl.uniform3fv(prog.u.u_sunDir, sunTrue);
        gl.uniform3fv(prog.u.u_sunCol, mix(look.sunColor, [1, 1, 1], 0.35));
        gl.uniform1f(prog.u.u_sunAmt, smooth(-1.2, 1.0, look.sun.alt) * (1 - 0.65 * look.cloud) * (1 - 0.6 * look.fog));
        gl.uniform1f(prog.u.u_stars, look.night * (1 - 0.85 * look.cloud) * (1 - 0.7 * look.fog));
        gl.uniform1f(prog.u.u_cover, clamp(look.cloud, 0.08, 1));
        gl.uniform1f(prog.u.u_time, ctx.time);
        gl.uniform1f(prog.u.u_seed, ctx.seed || 0);
        gl.uniform1f(prog.u.u_horizonFade, 1 - 0.5 * look.fog);
        gl.uniform2f(prog.u.u_wind, Math.cos(ctx.wind || 0) * 0.012, Math.sin(ctx.wind || 0) * 0.012);
        const dimS = ctx.base === 'dark' ? 0.7 : 1.0;
        const litC = mix(mix(hex('#f2f4f8'), look.sunColor, 0.45), hex(look.horizon), 0.15);
        gl.uniform3fv(prog.u.u_cloudLit, scale(litC, (0.25 + 0.75 * look.bright * (1 - 0.8 * look.night)) * dimS));
        gl.uniform3fv(prog.u.u_cloudShade, scale(mix(hex(look.zenith), hex('#7d8594'), 0.45 * (1 - look.night)), 0.8 * dimS));
        gl.uniform3fv(prog.u.u_skyTop, scale(hex(look.zenith), ctx.base === 'dark' ? 0.5 : 1));
        gl.uniform3fv(prog.u.u_skyLow, scale(hex(look.horizon), ctx.base === 'dark' ? 0.7 : 1));
        gl.uniform3fv(prog.u.u_haze, scale(hex(look.fogColor), (ctx.base === 'dark' ? 0.6 : 1) * (1 - 0.8 * look.night)));
        gl.uniform1f(prog.u.u_hazeAmt, clamp(0.35 + look.fog * 0.6 + look.haze * 0.4, 0, 1));
        gl.blendFuncSeparate(gl.ONE, gl.ONE_MINUS_SRC_ALPHA, gl.ZERO, gl.ONE);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

        gl.disable(gl.DEPTH_TEST);
        gl.uniform1f(prog.u.u_far, 0.0);
        gl.uniform1i(prog.u.u_mode, 0);
        gl.uniform3fv(prog.u.u_fogColor, hex(look.fogColor));
        gl.uniform1f(prog.u.u_fog, clamp(look.fog * 0.55 * (0.45 + 0.55 * zo) + look.haze * 0.22 * zo, 0, 0.85));
        gl.blendFuncSeparate(gl.ONE, gl.ONE_MINUS_SRC_ALPHA, gl.ZERO, gl.ONE);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

        gl.uniform1i(prog.u.u_mode, 1);
        gl.uniform3fv(prog.u.u_grade, look.grade);
        gl.uniform1f(prog.u.u_gradeAmt, look.gradeAmt);
        gl.uniform1f(prog.u.u_bright, look.bright);
        gl.uniform1f(prog.u.u_vignette, 0.32);
        gl.blendFuncSeparate(gl.DST_COLOR, gl.ZERO, gl.ZERO, gl.ONE);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);

        gl.uniform1i(prog.u.u_mode, 2);
        gl.uniform3fv(prog.u.u_glowDir, look.glowDir);
        gl.uniform3fv(prog.u.u_glowColor, look.sunColor);
        gl.uniform1f(prog.u.u_glow, look.glow * (ctx.base === 'dark' ? 0.8 : 1.0));
        gl.blendFuncSeparate(gl.ONE, gl.ONE, gl.ZERO, gl.ONE);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
      },
    };
  }

  // ---- building shadows ----------------------------------------------------------

  function hull(points) {
    const p = points.slice().sort((a, b) => a[0] - b[0] || a[1] - b[1]);
    if (p.length < 3) return p;
    const cross = (o, a, b) => (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    const lo = [], up = [];
    for (const q of p) { while (lo.length >= 2 && cross(lo[lo.length - 2], lo[lo.length - 1], q) <= 0) lo.pop(); lo.push(q); }
    for (let i = p.length - 1; i >= 0; i--) { const q = p[i]; while (up.length >= 2 && cross(up[up.length - 2], up[up.length - 1], q) <= 0) up.pop(); up.push(q); }
    up.pop(); lo.pop();
    return lo.concat(up);
  }

  /** Ground shadows: each footprint swept away from the sun by height / tan(altitude). */
  function shadowGeoJSON(buildings, sun, mLat, mLon) {
    const features = [];
    if (sun.alt < 3) return { type: 'FeatureCollection', features };
    const t = 1 / Math.tan(sun.alt * D2R);
    const dx = -Math.sin(sun.az * D2R), dy = -Math.cos(sun.az * D2R);
    for (const b of buildings) {
      const len = Math.min(b.h * t, b.h * 6, 160);
      const ox = dx * len / mLon, oy = dy * len / mLat;
      const pts = [];
      for (const p of b.ring) { pts.push(p); pts.push([p[0] + ox, p[1] + oy]); }
      const h = hull(pts);
      if (h.length < 3) continue;
      h.push(h[0]);
      features.push({ type: 'Feature', properties: {}, geometry: { type: 'Polygon', coordinates: [h] } });
    }
    return { type: 'FeatureCollection', features };
  }

  root.SceneFX = { sunPosition, solarHour, atmosphere, fetchWeather, makeContext, waterLayer, cloudLayer, postLayer, trafficLayer,
    shadowGeoJSON, MOODS: Object.keys(MOODS), hex, toHex, mix };
})(window);
