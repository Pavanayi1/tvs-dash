/*
 * Cinematic 3D ride replay (PROTOTYPE).
 *
 * Draws a recorded ride on a 3D map: real terrain for the hills, extruded
 * buildings in town, trees grown from OpenStreetMap woods and parks, textured
 * roads, and either a dark map or satellite imagery. The route glows (or is
 * coloured by speed) behind a 3D arrow, followed by a chase camera. The same
 * timeline drives live playback and frame-by-frame video rendering, so a
 * render looks exactly like what plays on screen.
 *
 * Smoothness: the whole camera path is worked out once, up front, and
 * low-pass filtered in film time, so the camera turns, climbs and moves
 * without sudden starts or stops. The film also slows down through bends.
 *
 * Data comes from the app through window.NavigatorBridge (see
 * CinematicRideScreen.kt): a road-snapped line in lon/lat, its cumulative
 * metres, and the recorded GPS samples placed along it (distance, speed, time).
 *
 * Map data: OpenFreeMap vector tiles (OpenMapTiles schema, OpenStreetMap
 * data), AWS Terrain Tiles (terrarium elevation) and, in satellite mode, Esri
 * World Imagery. None needs a key.
 */
'use strict';

const Bridge = window.NavigatorBridge || {
  // Lets the page open in a desktop browser for debugging, with no ride.
  getRide: () => '{"line":[],"d":[],"samples":[],"title":"","snapped":false,"note":""}',
  onReady() {}, onState() {}, onError(m) { console.error(m); }, log(m) { console.log(m); },
  onRenderStart() { return true; }, onRenderFrame() { return true; }, onRenderEnd() {},
};

const STYLE_URL = 'https://tiles.openfreemap.org/styles/dark';
const DEM_URL = 'https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png';
const SAT_URL = 'https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}';
const SAT_CREDIT = 'Imagery © Esri, Maxar, Earthstar Geographics';
const D2R = Math.PI / 180, R2D = 180 / Math.PI;
// TVS: hills exaggerated for drama (the app passes 1x / 2.5x / 4x in the ride JSON).
const EXAGGERATION_DEFAULT = 2.5;

// Glow colours, from the soft outer bloom to the white-hot centre.
const BLOOM = '#ff5a00', OUTER = '#ff7417', GLOW = '#ffa040', CORE = '#fff7ec';
const ORANGE = '#ff6a00';
const CLEAR = 'rgba(0,0,0,0)';

// Speed heatmap: red where you crawled, through orange/yellow, green when
// flowing, cyan when properly quick. Mirrored in the Kotlin legend.
const SPEED_STOPS = [[0, '#e5383b'], [15, '#f77f00'], [30, '#fcbf49'], [50, '#57cc99'], [80, '#22d3ee']];

const ride = JSON.parse(Bridge.getRide());
const LINE = ride.line;            // [[lon, lat], ...]
const CUM = ride.d;                // metres along LINE per vertex
const SAMPLES = ride.samples;      // [[distM, speedKmh, timeMs], ...]
const TOTAL = CUM.length ? CUM[CUM.length - 1] : 0;
const EXAGGERATION = ride.exaggeration > 0 ? ride.exaggeration : EXAGGERATION_DEFAULT;

// ---- film timeline ---------------------------------------------------------
// About one second of film per 150 m of road, kept between 28 and 80 s.
// Five seconds of swooping in from the overview, five pulling back out.
const INTRO = 5.0, OUTRO = 5.0;
const FILM = Math.max(28, Math.min(80, TOTAL / 150 + INTRO + OUTRO));
const CHASE = FILM - INTRO - OUTRO;

// Chase camera framing.
const CHASE_ZOOM = 16.6, CHASE_PITCH = 57, LEAD_M = 30;

let mode = 'glow';     // 'glow' | 'heat'
let base = ride.base === 'dark' ? 'dark' : 'satellite';  // TVS: satellite by default
let t = 0;             // film seconds
let playing = false;
let rendering = false;
let cancelRender = false;
let map;
let overview;          // {center, zoom, bearing, elevation}
let treesReady = Promise.resolve();
let treeCount = 0;

// ---- small maths -----------------------------------------------------------

function clamp(v, a, b) { return Math.max(a, Math.min(b, v)); }
function lerp(a, b, u) { return a + (b - a) * u; }
function smooth01(u) { u = clamp(u, 0, 1); return u * u * (3 - 2 * u); }
/** Ken Perlin's smootherstep: zero velocity and zero acceleration at both ends. */
function smoother01(u) { u = clamp(u, 0, 1); return u * u * u * (u * (u * 6 - 15) + 10); }

function lowerIndex(arr, v, key) {
  let lo = 0, hi = arr.length - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    // key may be 0 (the first column), so test for undefined, not truthiness.
    if ((key === undefined ? arr[mid] : arr[mid][key]) <= v) lo = mid; else hi = mid - 1;
  }
  return lo;
}

/** Gaussian low-pass of a series (edges held), sigma in samples. */
function gauss(src, sigma) {
  const n = src.length, out = new Float64Array(n);
  if (sigma < 0.5 || n < 3) { out.set(src); return out; }
  const r = Math.ceil(sigma * 3), w = new Float64Array(2 * r + 1);
  let sum = 0;
  for (let i = -r; i <= r; i++) { w[i + r] = Math.exp(-(i * i) / (2 * sigma * sigma)); sum += w[i + r]; }
  for (let i = 0; i < w.length; i++) w[i] /= sum;
  for (let i = 0; i < n; i++) {
    let acc = 0;
    for (let k = -r; k <= r; k++) acc += src[clamp(i + k, 0, n - 1)] * w[k + r];
    out[i] = acc;
  }
  return out;
}

/** Linear lookup into an evenly spaced table at fractional index x. */
function sample(arr, x) {
  const n = arr.length;
  if (x <= 0) return arr[0];
  if (x >= n - 1) return arr[n - 1];
  const i = Math.floor(x), u = x - i;
  return arr[i] + (arr[i + 1] - arr[i]) * u;
}

function pointAt(d) {
  if (!LINE.length) return [0, 0];
  d = clamp(d, 0, TOTAL);
  const i = lowerIndex(CUM, d);
  if (i >= LINE.length - 1) return LINE[LINE.length - 1];
  const seg = CUM[i + 1] - CUM[i];
  const u = seg > 0 ? (d - CUM[i]) / seg : 0;
  return [lerp(LINE[i][0], LINE[i + 1][0], u), lerp(LINE[i][1], LINE[i + 1][1], u)];
}

function angleDiff(a, b) { return ((b - a + 540) % 360) - 180; }

/** Recorded speed around distance d, averaged over +-60 m. */
function speedAt(d) {
  if (!SAMPLES.length) return 0;
  let sum = 0, n = 0;
  let i = Math.max(0, lowerIndex(SAMPLES, d - 60, 0));
  for (; i < SAMPLES.length && SAMPLES[i][0] <= d + 60; i++) { sum += SAMPLES[i][1]; n++; }
  if (n) return sum / n;
  return SAMPLES[clamp(lowerIndex(SAMPLES, d, 0), 0, SAMPLES.length - 1)][1];
}

function timeAt(d) {
  if (!SAMPLES.length) return 0;
  const i = lowerIndex(SAMPLES, d, 0);
  const a = SAMPLES[i], b = SAMPLES[Math.min(i + 1, SAMPLES.length - 1)];
  const u = b[0] > a[0] ? clamp((d - a[0]) / (b[0] - a[0]), 0, 1) : 0;
  return lerp(a[2], b[2], u);
}

function speedColor(kmh) {
  for (let i = 1; i < SPEED_STOPS.length; i++) {
    if (kmh <= SPEED_STOPS[i][0]) {
      const [s0, c0] = SPEED_STOPS[i - 1], [s1, c1] = SPEED_STOPS[i];
      return mixHex(c0, c1, (kmh - s0) / (s1 - s0));
    }
  }
  return SPEED_STOPS[SPEED_STOPS.length - 1][1];
}

function mixHex(a, b, u) {
  const pa = [1, 3, 5].map(i => parseInt(a.substr(i, 2), 16));
  const pb = [1, 3, 5].map(i => parseInt(b.substr(i, 2), 16));
  return '#' + pa.map((v, i) => Math.round(lerp(v, pb[i], u)).toString(16).padStart(2, '0')).join('');
}

// Speed sampled at fixed fractions of the route, once.
const HEAT_N = 160;
const HEAT = Array.from({ length: HEAT_N + 1 }, (_, i) => speedColor(speedAt(TOTAL * i / HEAT_N)));

// ---- the route, resampled every 5 m in local metres ------------------------

const STEP = 5;
const NS = Math.max(2, Math.ceil(TOTAL / STEP) + 1);
const LON0 = LINE.length ? LINE[0][0] : 0, LAT0 = LINE.length ? LINE[0][1] : 0;
const M_LAT = 110540, M_LON = 111320 * Math.cos(LAT0 * D2R);
const RX = new Float64Array(NS), RY = new Float64Array(NS);
for (let k = 0; k < NS; k++) {
  const p = pointAt(k * STEP);
  RX[k] = (p[0] - LON0) * M_LON; RY[k] = (p[1] - LAT0) * M_LAT;
}
function toLngLat(x, y) { return [LON0 + x / M_LON, LAT0 + y / M_LAT]; }

// The line that glows: the route lightly smoothed (~10 m), which irons out
// the tiny zig-zags road snapping can leave at hairpin tips (wide blurred
// lines turn those into spikes). The arrow rides this same line, so it always
// sits exactly on the head of the glow.
const DISPLAY = (() => {
  const sx = gauss(RX, 2), sy = gauss(RY, 2);
  sx[0] = RX[0]; sy[0] = RY[0]; sx[NS - 1] = RX[NS - 1]; sy[NS - 1] = RY[NS - 1];
  const cum = new Float64Array(NS), coords = [];
  for (let k = 0; k < NS; k++) {
    if (k) cum[k] = cum[k - 1] + Math.hypot(sx[k] - sx[k - 1], sy[k] - sy[k - 1]);
    coords.push(toLngLat(sx[k], sy[k]));
  }
  return { x: sx, y: sy, cum, coords };
})();

/** Point on the glowing line at the same fraction of the ride as distance d. */
function displayPointAt(d) {
  const target = (TOTAL > 0 ? clamp(d / TOTAL, 0, 1) : 0) * DISPLAY.cum[NS - 1];
  const k = Math.min(lowerIndex(DISPLAY.cum, target), NS - 2);
  const span = DISPLAY.cum[k + 1] - DISPLAY.cum[k];
  const u = span > 0 ? clamp((target - DISPLAY.cum[k]) / span, 0, 1) : 0;
  return toLngLat(lerp(DISPLAY.x[k], DISPLAY.x[k + 1], u), lerp(DISPLAY.y[k], DISPLAY.y[k + 1], u));
}

// Direction of travel, smoothed over ~40 m of road and unwrapped (no 359->0 jumps).
const HEAD = (() => {
  const hx = new Float64Array(NS), hy = new Float64Array(NS);
  for (let k = 0; k < NS; k++) {
    const a = Math.min(k, NS - 2);
    const dx = RX[a + 1] - RX[a], dy = RY[a + 1] - RY[a], len = Math.hypot(dx, dy);
    if (len > 0) { hx[k] = dx / len; hy[k] = dy / len; } else if (k) { hx[k] = hx[k - 1]; hy[k] = hy[k - 1]; } else hy[k] = 1;
  }
  const sx = gauss(hx, 8), sy = gauss(hy, 8), out = new Float64Array(NS);
  for (let k = 0; k < NS; k++) {
    let h = Math.atan2(sx[k], sy[k]) * R2D;
    if (k) h = out[k - 1] + angleDiff(out[k - 1], h);
    out[k] = h;
  }
  return out;
})();
const headingAtD = d => sample(HEAD, d / STEP);

// Film pace: each metre costs film time. Bends cost more (the camera slows
// into hairpins instead of whipping round them), so does crawling traffic,
// and where you actually stopped the camera holds for a moment.
const COST = (() => {
  const curv = new Float64Array(NS), spd = new Float64Array(NS);
  for (let k = 1; k < NS; k++) curv[k] = Math.abs(HEAD[k] - HEAD[k - 1]) / STEP; // degrees per metre
  for (let k = 0; k < NS; k++) spd[k] = speedAt(k * STEP);
  const sm = gauss(curv, 20), ss = gauss(spd, 10);
  const cum = new Float64Array(NS);
  for (let k = 1; k < NS; k++) {
    const slow = clamp((25 - ss[k]) / 20, 0, 1); // 1 at 5 km/h and below, 0 from 25 km/h
    cum[k] = cum[k - 1] + STEP * (1 + Math.min(4, sm[k] * 2.2) + 1.4 * slow);
  }
  // Stops: samples that stayed within 15 m for 15 s or more.
  const perSec = cum[NS - 1] / Math.max(1, CHASE);
  const extra = new Float64Array(NS);
  for (let i = 0; i < SAMPLES.length;) {
    let j = i;
    while (j + 1 < SAMPLES.length && SAMPLES[j + 1][0] - SAMPLES[i][0] < 15) j++;
    const dur = (SAMPLES[j][2] - SAMPLES[i][2]) / 1000;
    if (dur >= 15) extra[clamp(Math.round(SAMPLES[i][0] / STEP), 1, NS - 1)] += Math.min(2.5, 0.6 + dur / 60) * perSec;
    i = j + 1;
  }
  let add = 0;
  for (let k = 0; k < NS; k++) { add += extra[k]; cum[k] += add; }
  return cum;
})();

// Elevation along the route (metres, unexaggerated), filled by loadElevation(),
// plus a sampler for anywhere in AREA ([w, s, e, n]).
let ELEV = null, ELEV_AT = null, AREA = null;

// ---- the camera path, worked out once --------------------------------------

const TABLE_HZ = 30;
// The camera never swings faster than this (degrees per second of film); in a
// hairpin it looks round the bend a moment later instead of whipping.
const MAX_TURN = 32;

/** Limits how fast a series may change, run both ways so it doesn't lag. */
function slewLimit(x, maxStep) {
  const n = x.length, f = new Float64Array(n), b = new Float64Array(n), out = new Float64Array(n);
  f[0] = x[0];
  for (let i = 1; i < n; i++) f[i] = f[i - 1] + clamp(x[i] - f[i - 1], -maxStep, maxStep);
  b[n - 1] = x[n - 1];
  for (let i = n - 2; i >= 0; i--) b[i] = b[i + 1] + clamp(x[i] - b[i + 1], -maxStep, maxStep);
  for (let i = 0; i < n; i++) out[i] = (f[i] + b[i]) / 2;
  return out;
}
let CAM = null; // {d, x, y, head, elev} Float64Arrays over the chase, TABLE_HZ samples/s

function buildCameraTable() {
  const n = Math.max(2, Math.ceil(CHASE * TABLE_HZ) + 1);
  // Speed profile: ease up to pace over 2.5 s, ease down at the end.
  const RAMP = 2.5;
  const prog = new Float64Array(n);
  for (let i = 1; i < n; i++) {
    const s = i / TABLE_HZ;
    const v = smoother01(s / RAMP) * smoother01((CHASE - s) / RAMP) + 1e-4;
    prog[i] = prog[i - 1] + v;
  }
  const costTotal = COST[NS - 1];
  const d = new Float64Array(n), x = new Float64Array(n), y = new Float64Array(n),
    head = new Float64Array(n), elev = new Float64Array(n);
  for (let i = 0; i < n; i++) {
    const target = prog[i] / prog[n - 1] * costTotal;
    const k = lowerIndex(COST, target);
    const span = k < NS - 1 ? COST[k + 1] - COST[k] : 1;
    const dd = clamp((k + (k < NS - 1 ? (target - COST[k]) / span : 0)) * STEP, 0, TOTAL);
    d[i] = dd;
    const ahead = clamp(dd + LEAD_M, 0, TOTAL) / STEP;
    x[i] = sample(RX, ahead); y[i] = sample(RY, ahead);
    head[i] = headingAtD(dd + 15);
    elev[i] = ELEV ? sample(ELEV, ahead) : 0;
  }
  // Low-pass everything in film time: turns ease in and out (~0.7 s), the
  // camera's target glides, and it rises and falls with the hills gently.
  CAM = {
    n, d,
    x: gauss(x, 0.3 * TABLE_HZ), y: gauss(y, 0.3 * TABLE_HZ),
    head: gauss(slewLimit(gauss(head, 0.7 * TABLE_HZ), MAX_TURN / TABLE_HZ), 0.4 * TABLE_HZ),
    elev: gauss(elev, 1.0 * TABLE_HZ),
  };
}

function chaseCamera(s) {
  const x = clamp(s, 0, CHASE) * TABLE_HZ;
  return {
    center: toLngLat(sample(CAM.x, x), sample(CAM.y, x)),
    zoom: CHASE_ZOOM, pitch: CHASE_PITCH,
    bearing: ((sample(CAM.head, x) % 360) + 360) % 360,
    elevation: sample(CAM.elev, x) * EXAGGERATION,
  };
}

/** Distance ridden at film time tt. */
function distAt(tt) {
  if (tt <= INTRO) return 0;
  if (tt >= INTRO + CHASE) return TOTAL;
  return sample(CAM.d, (tt - INTRO) * TABLE_HZ);
}

/**
 * Blends two cameras the way a drone shot would: the move across the ground
 * happens while zoomed out, so on screen it travels at an even pace instead of
 * rushing at the end.
 */
function flyBlend(a, b, u) {
  const zoom = lerp(a.zoom, b.zoom, u);
  const dz = b.zoom - a.zoom;
  const f = Math.abs(dz) < 0.05 ? u
    : (Math.pow(2, -a.zoom) - Math.pow(2, -zoom)) / (Math.pow(2, -a.zoom) - Math.pow(2, -b.zoom));
  return {
    center: [lerp(a.center[0], b.center[0], f), lerp(a.center[1], b.center[1], f)],
    zoom,
    pitch: lerp(a.pitch, b.pitch, u),
    bearing: (a.bearing + angleDiff(a.bearing, b.bearing) * u + 360) % 360,
    elevation: lerp(a.elevation, b.elevation, f),
  };
}

// The film opens and closes looking out to the horizon, so the sky (sun,
// clouds, stars) is in shot; the chase itself looks down at the road.
const SKY_PITCH = 84;

/** Looking out at the sky: toward the sun while it's up, else the usual heading. */
function skyBearing(d, fallback) {
  if (!window.SceneFX || !FX) return fallback;
  const sun = lookAt(d).sun;
  return sun.alt > -3 && sun.alt < 25 ? (sun.az + 360) % 360 : fallback;
}

function cameraAt(tt) {
  if (tt < INTRO) {
    const start = Object.assign({}, overview, { pitch: SKY_PITCH, bearing: skyBearing(0, overview.bearing) });
    return flyBlend(start, chaseCamera(0), smoother01(tt / INTRO));
  }
  if (tt > INTRO + CHASE) {
    const end = Object.assign({}, overview, { bearing: skyBearing(TOTAL, overview.bearing + 30), pitch: SKY_PITCH });
    return flyBlend(chaseCamera(CHASE), end, smoother01((tt - INTRO - CHASE) / OUTRO));
  }
  return chaseCamera(tt - INTRO);
}

/** Progress of the glowing "ridden" part, 0..1. */
function progressAt(tt) { return TOTAL > 0 ? distAt(tt) / TOTAL : 0; }

function gradient(variant, p) {
  // variant: 'bloom' | 'outer' | 'glow' | 'core'
  if (p <= 0.0005) return ['interpolate', ['linear'], ['line-progress'], 0, CLEAR, 1, CLEAR];
  const stops = [];
  const colorAt = (f) => {
    if (mode === 'heat') {
      const c = HEAT[Math.round(f * HEAT_N)];
      return variant === 'core' ? mixHex(c, '#ffffff', 0.55) : variant === 'glow' ? mixHex(c, '#ffffff', 0.15) : c;
    }
    return { bloom: BLOOM, outer: OUTER, glow: GLOW, core: CORE }[variant];
  };
  const steps = mode === 'heat' ? HEAT_N : 1;
  for (let i = 0; i <= steps; i++) {
    const f = i / steps;
    if (f >= p) break;
    stops.push(f, colorAt(f));
  }
  if (p < 1) {
    stops.push(p, colorAt(p));
    stops.push(Math.min(1, p + 0.0001), CLEAR);
    if (p + 0.0001 < 1) stops.push(1, CLEAR);
  } else if (stops[stops.length - 2] < 1) {
    stops.push(1, colorAt(1));
  }
  return ['interpolate', ['linear'], ['line-progress'], ...stops];
}

/** A 3D arrow footprint (metres) at p, pointing along heading h, scaled for the zoom. */
function arrowPolygon(p, h, zoom) {
  const scale = clamp(Math.pow(2, CHASE_ZOOM - zoom), 1, 3.5); // grows a little when zoomed out, never huge
  const L = 30 * scale, W = 18 * scale;
  const shape = [[0, L / 2], [W / 2, -L / 2], [0, -L / 4], [-W / 2, -L / 2], [0, L / 2]];
  const c = Math.cos(h * D2R), s = Math.sin(h * D2R);
  const mLat = 1 / 110540, mLon = 1 / (111320 * Math.cos(p[1] * D2R));
  return shape.map(([x, y]) => {
    const xr = x * c + y * s;    // east
    const yr = -x * s + y * c;   // north
    return [p[0] + xr * mLon, p[1] + yr * mLat];
  });
}

let lastGradientKey = null;
const ROUTE_LAYERS = ['route-glow-outer', 'route-glow', 'route-core'];
const ROUTE_VARIANT = { 'route-glow-outer': 'outer', 'route-glow': 'glow', 'route-core': 'core' };

/** Puts frame tt on the map: camera, ridden-route gradient, arrow. Deterministic. */
function setFrame(tt) {
  t = clamp(tt, 0, FILM);
  const cam = cameraAt(t);
  const d = distAt(t);
  const p = progressAt(t);

  const opts = { center: cam.center, zoom: cam.zoom, pitch: cam.pitch, bearing: cam.bearing };
  if (ELEV) opts.elevation = cam.elevation;
  map.jumpTo(opts);
  updateLook(t, d, cam.zoom);

  const key = mode + ':' + p.toFixed(4);
  if (key !== lastGradientKey) {
    lastGradientKey = key;
    for (const id of ROUTE_LAYERS) map.setPaintProperty(id, 'line-gradient', gradient(ROUTE_VARIANT[id], p));
    map.setGlobalStateProperty('progress', p);
  }

  const pos = displayPointAt(d);
  const h = ((headingAtD(d) % 360) + 360) % 360;
  updateStreak(d);
  const showRider = t < FILM - OUTRO * 0.5;
  map.getSource('rider').setData({
    type: 'FeatureCollection',
    features: showRider ? [
      { type: 'Feature', properties: { kind: 'arrow' }, geometry: { type: 'Polygon', coordinates: [arrowPolygon(pos, h, cam.zoom)] } },
      { type: 'Feature', properties: { kind: 'halo' }, geometry: { type: 'Point', coordinates: pos } },
    ] : [],
  });
}

// Red light streaks behind the rider when riding fast (strongest at night).
let lastStreak = -1;
function updateStreak(d) {
  const look = FX && FX.look;
  const fast = clamp((speedAt(d) - 35) / 40, 0, 1);
  const k = +(fast * (0.45 + 0.55 * (look ? look.night : 0)) * (t < FILM - OUTRO * 0.5 ? 1 : 0)).toFixed(3);
  if (k !== lastStreak) { lastStreak = k; map.setGlobalStateProperty('streak', k); }
  const src = map.getSource('streak');
  if (!src) return;
  if (k <= 0) { src.setData({ type: 'FeatureCollection', features: [] }); return; }
  const L = 30 + 130 * fast, coords = [];
  for (let m = Math.max(0, d - L); m < d; m += 4) coords.push(displayPointAt(m));
  coords.push(displayPointAt(d));
  src.setData(coords.length < 2 ? { type: 'FeatureCollection', features: [] }
    : { type: 'Feature', properties: {}, geometry: { type: 'LineString', coordinates: coords } });
}

/** Countries that drive on the left (rough boxes), for which lane traffic uses. */
function keepsLeft(lon, lat) {
  const boxes = [[68, 6, 98, 36], [-11, 49, 2, 61], [123, 24, 146, 46], [112, -44, 154, -10], [166, -48, 179, -34],
    [16, -35, 33, -22], [95, -11, 141, 7], [97, 5, 106, 21], [79, 5, 82, 10]];
  return boxes.some(([w, s2, e, n]) => lon >= w && lon <= e && lat >= s2 && lat <= n);
}

function hud() {
  const d = distAt(t);
  return {
    t, film: FILM, playing, mode, base,
    speed: Math.round(speedAt(d)),
    distKm: +(d / 1000).toFixed(2),
    totalKm: +(TOTAL / 1000).toFixed(2),
    timeMs: Math.round(timeAt(d)),
  };
}

let lastStateMs = 0;
function pushState(force) {
  const now = performance.now();
  if (!force && now - lastStateMs < 200) return;
  lastStateMs = now;
  Bridge.onState(JSON.stringify(hud()));
}

// ---- live playback ---------------------------------------------------------

let lastTick = 0;
function tick(now) {
  if (!playing) return;
  // Cap the step so a stalled frame doesn't make the camera leap.
  const dt = lastTick ? Math.min(0.05, (now - lastTick) / 1000) : 0;
  lastTick = now;
  let next = t + dt;
  if (next >= FILM) { next = FILM; playing = false; }
  setFrame(next);
  pushState(!playing);
  if (playing) requestAnimationFrame(tick);
}

window.cinematic = {
  play() {
    if (rendering || !map) return;
    if (t >= FILM) t = 0;
    playing = true; lastTick = 0;
    requestAnimationFrame(tick);
    pushState(true);
  },
  pause() { playing = false; pushState(true); },
  seek(fraction) { if (rendering || !map) return; setFrame(clamp(fraction, 0, 1) * FILM); pushState(true); },
  setMode(m) {
    mode = m === 'heat' ? 'heat' : 'glow';
    lastGradientKey = null;
    if (map) {
      map.setLayoutProperty('slow-heat', 'visibility', mode === 'heat' ? 'visible' : 'none');
      map.setGlobalStateProperty('heat', mode === 'heat');
      setFrame(t);
    }
    pushState(true);
  },
  setBase(b) {
    if (rendering) return;
    base = b === 'satellite' ? 'satellite' : 'dark';
    if (map) applyBase();
    pushState(true);
  },
  /** fps 15/30; width of the video in pixels (720 or 1080). */
  render(fps, width) { renderFilm(fps || 30, width || 1080); },
  cancelRender() { cancelRender = true; },
  /** Testing: replay the ride as if it started at this sun-clock hour (null = real time). */
  setClock(hour) {
    clockShiftMs = hour == null ? 0 : ((hour - SceneFX.solarHour(START_MS, LON0) + 36) % 24 - 12) * 3600e3;
    if (map) { applyBase(); map.getSource('shadows') && refreshShadows(); }
  },
  // ---- desktop Render Station: the computer drives frames itself ----
  /** Locks the page for rendering and sizes the map for a video `width` px wide. */
  async prepareRender(width) {
    playing = false; rendering = true;
    await treesReady;
    map.setPixelRatio(clamp(width / map.getContainer().clientWidth, 0.5, 4));
    await waitIdle();
    return { film: FILM, w: map.getCanvas().width, h: map.getCanvas().height };
  },
  /** Draws film time tt and resolves (with the HUD values) once the map has finished loading it. */
  async renderFrame(tt) { setFrame(tt); await waitIdle(); return hud(); },
  canvas() { return map.getCanvas(); },
  finishRender() { rendering = false; },
  setFog(v) { fogOverride = v == null ? null : clamp(v, 0, 1); if (map) applyBase(); },
  setMood(m) { if (SceneFX.MOODS.includes(m)) MOOD = m; if (map) applyBase(); },
};

let BUILDINGS = [];
function refreshShadows() {
  const mid = rideLook();
  if (mid) map.getSource('shadows').setData(SceneFX.shadowGeoJSON(BUILDINGS, mid.sun, M_LAT, M_LON));
}

// ---- frame-by-frame render -------------------------------------------------

function waitIdle() {
  return new Promise(resolve => {
    let done = false;
    const finish = () => { if (!done) { done = true; resolve(); } };
    map.once('idle', finish);
    map.triggerRepaint();
    setTimeout(finish, 8000); // never stall the render on one slow tile
  });
}

async function renderFilm(fps, width) {
  if (rendering || !map) return;
  playing = false;
  rendering = true;
  cancelRender = false;
  await treesReady;
  const frames = Math.round(FILM * fps);
  // Draw the map at the video's own width so frames aren't upscaled.
  const restoreRatio = map.getPixelRatio();
  map.setPixelRatio(clamp(width / map.getContainer().clientWidth, 1, 3));
  await waitIdle();
  const canvas = map.getCanvas();
  const credits = '© OpenStreetMap contributors · OpenMapTiles · OpenFreeMap · AWS Terrain Tiles' +
    (base === 'satellite' ? ' · ' + SAT_CREDIT : '');
  if (!Bridge.onRenderStart(frames, fps, canvas.width, canvas.height, credits)) {
    rendering = false; map.setPixelRatio(restoreRatio); return;
  }
  let cancelled = false;
  const quality = width >= 1080 ? 0.9 : 0.86;
  const started = performance.now();
  try {
    for (let i = 0; i < frames; i++) {
      if (cancelRender) { cancelled = true; break; }
      setFrame(i / fps);
      await waitIdle();
      const jpeg = canvas.toDataURL('image/jpeg', quality);
      const ok = Bridge.onRenderFrame(i, jpeg.substring(jpeg.indexOf(',') + 1), JSON.stringify(hud()));
      if (!ok) { cancelled = true; break; }
    }
  } catch (e) {
    cancelled = true;
    Bridge.onError('Render failed: ' + e);
  }
  Bridge.log('render ' + (cancelled ? 'cancelled' : 'done') + ' in ' + Math.round((performance.now() - started) / 1000) + ' s');
  rendering = false;
  map.setPixelRatio(restoreRatio);
  Bridge.onRenderEnd(cancelled);
  pushState(true);
}

// ---- elevation along the route ---------------------------------------------

/**
 * Reads terrarium elevation tiles for the ride's area so the camera can follow
 * a smoothed height profile, rather than MapLibre's per-frame terrain probe
 * (which bobs as the camera crosses every little bump).
 */
async function loadElevation() {
  const lons = LINE.map(c => c[0]), lats = LINE.map(c => c[1]);
  // Wide margin: water and clouds around the route need heights too.
  const w = Math.min(...lons) - 0.035, e = Math.max(...lons) + 0.035;
  const s = Math.min(...lats) - 0.035, n = Math.max(...lats) + 0.035;
  const tx = (lon, z) => (lon + 180) / 360 * Math.pow(2, z);
  const ty = (lat, z) => { const r = lat * D2R; return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * Math.pow(2, z); };
  let z = 12;
  while (z > 7 && (Math.floor(tx(e, z)) - Math.floor(tx(w, z)) + 1) * (Math.floor(ty(s, z)) - Math.floor(ty(n, z)) + 1) > 36) z--;
  const x0 = Math.floor(tx(w, z)), x1 = Math.floor(tx(e, z)), y0 = Math.floor(ty(n, z)), y1 = Math.floor(ty(s, z));
  const tiles = new Map();
  const jobs = [];
  for (let x = x0; x <= x1; x++) for (let y = y0; y <= y1; y++) {
    jobs.push((async () => {
      const res = await fetch(DEM_URL.replace('{z}', z).replace('{x}', x).replace('{y}', y));
      if (!res.ok) throw new Error('HTTP ' + res.status);
      const bmp = await createImageBitmap(await res.blob());
      const c = new OffscreenCanvas(bmp.width, bmp.height);
      const ctx = c.getContext('2d', { willReadFrequently: true });
      ctx.drawImage(bmp, 0, 0);
      const px = ctx.getImageData(0, 0, bmp.width, bmp.height).data;
      const h = new Float32Array(bmp.width * bmp.height);
      for (let i = 0; i < h.length; i++) h[i] = px[i * 4] * 256 + px[i * 4 + 1] + px[i * 4 + 2] / 256 - 32768;
      tiles.set(x + '/' + y, { h, size: bmp.width });
    })());
  }
  await Promise.all(jobs);
  const at = (lon, lat) => {
    const fx = tx(lon, z), fy = ty(lat, z);
    const tile = tiles.get(Math.floor(fx) + '/' + Math.floor(fy));
    if (!tile) return 0;
    const S = tile.size;
    const px = clamp((fx - Math.floor(fx)) * S - 0.5, 0, S - 1.001), py = clamp((fy - Math.floor(fy)) * S - 0.5, 0, S - 1.001);
    const ix = Math.floor(px), iy = Math.floor(py), u = px - ix, v = py - iy;
    const g = (a, b) => tile.h[b * S + a];
    return lerp(lerp(g(ix, iy), g(ix + 1, iy), u), lerp(g(ix, iy + 1), g(ix + 1, iy + 1), u), v);
  };
  const raw = new Float64Array(NS);
  for (let k = 0; k < NS; k++) { const ll = toLngLat(RX[k], RY[k]); raw[k] = at(ll[0], ll[1]); }
  ROAD = roadProfile(raw);
  ELEV = ROAD;           // the camera rides the road surface
  buildRouteGrid();
  // Everything placed on the ground (cars, water, clouds) sees the same cut road.
  ELEV_AT = (lon, lat) => flattenAt((lon - LON0) * M_LON, (lat - LAT0) * M_LAT, at(lon, lat));
  AREA = [w, s, e, n];
  return { z, tiles: tiles.size, min: Math.round(Math.min(...ELEV)), max: Math.round(Math.max(...ELEV)) };
}

// ---- the road surface: smooth, flat, cut into hillsides --------------------
//
// The ride's road gets its own height profile: long, gentle grades where the
// land really climbs, dead flat where it's nearly level, never steeper than a
// real road. The terrain tiles are then rewritten around the route: a flat
// bench the width of the road at that height, blending back to the natural
// ground through a cutting on the uphill side and an embankment downhill
// (wider where the difference is bigger). Every terrain tile near the route
// passes through flattenTile() via the 'flatdem' protocol.

let ROAD = null;                   // road height (m, unexaggerated) every STEP along the route
const FLAT_HALF = 7;               // half-width of the flat bench (m)
const FLAT_BLEND_MAX = 60;         // widest cutting / embankment (m)
const FLAT_R = FLAT_HALF + FLAT_BLEND_MAX;

function roadProfile(raw) {
  const base = gauss(raw, 20);                 // ~100 m: follows real hills
  const wide = gauss(raw, 70);                 // ~350 m: levels out small undulations
  const out = new Float64Array(NS);
  for (let k = 0; k < NS; k++) {
    const a = Math.max(0, k - 40), b = Math.min(NS - 1, k + 40);
    const grade = Math.abs(wide[b] - wide[a]) / Math.max(1, (b - a) * STEP);
    const flat = smooth01((0.03 - grade) / 0.02);           // 1 below 1% grade, 0 above 3%
    out[k] = lerp(base[k], wide[k], flat);
  }
  // No steeper than 10%, then round off the grade changes.
  return gauss(slewLimit(out, 0.10 * STEP), 6);
}

let ROUTE_GRID = null;
const RG_CELL = 70;
function buildRouteGrid() {
  ROUTE_GRID = new Map();
  for (let k = 0; k < NS; k++) {
    const key = Math.floor(RX[k] / RG_CELL) * 100003 + Math.floor(RY[k] / RG_CELL);
    let a = ROUTE_GRID.get(key);
    if (!a) ROUTE_GRID.set(key, a = []);
    a.push(k);
  }
}

/** How much of the road surface wins at distance d from the centre line, for a height difference diff. */
function flatWeight(d, diff) {
  if (d <= FLAT_HALF) return 1;
  const blend = clamp(12 + 1.4 * Math.abs(diff), 12, FLAT_BLEND_MAX);
  return 1 - smooth01((d - FLAT_HALF) / blend);
}

/** Ground height h at local metres (x, y) once the road is cut in. */
function flattenAt(x, y, h) {
  if (!ROAD || !ROUTE_GRID) return h;
  const cx = Math.floor(x / RG_CELL), cy = Math.floor(y / RG_CELL);
  let best = Infinity, bk = -1;
  for (let i = -1; i <= 1; i++) for (let j = -1; j <= 1; j++) {
    const ks = ROUTE_GRID.get((cx + i) * 100003 + cy + j);
    if (!ks) continue;
    for (const k of ks) {
      const d = (RX[k] - x) * (RX[k] - x) + (RY[k] - y) * (RY[k] - y);
      if (d < best) { best = d; bk = k; }
    }
  }
  if (bk < 0) return h;
  const d = Math.sqrt(best);
  if (d >= FLAT_R) return h;
  return lerp(h, ROAD[bk], flatWeight(d, h - ROAD[bk]));
}

const t2lon = (x, z) => x / Math.pow(2, z) * 360 - 180;
const t2lat = (y, z) => { const n = Math.PI - 2 * Math.PI * y / Math.pow(2, z); return R2D * Math.atan(Math.sinh(n)); };
let ELEVATION_READY = Promise.resolve();

/** Terrain tile loader: fetches the terrarium tile and cuts the road in if it's near the route. */
async function flatDemTile(params, abort) {
  const m = /flatdem:\/\/(\d+)\/(\d+)\/(\d+)/.exec(params.url);
  const z = +m[1], x = +m[2], y = +m[3];
  const res = await fetch(DEM_URL.replace('{z}', z).replace('{x}', x).replace('{y}', y), { signal: abort.signal });
  if (!res.ok) throw new Error('HTTP ' + res.status);
  const buf = await res.arrayBuffer();
  await ELEVATION_READY;
  if (!ROAD) return { data: buf };
  try {
    const out = await flattenTile(buf, z, x, y);
    return { data: out || buf };
  } catch (e) {
    Bridge.log('flatten ' + z + '/' + x + '/' + y + ' failed: ' + e);
    return { data: buf };
  }
}

async function flattenTile(buf, z, x, y) {
  // Route samples within reach of this tile.
  const w = t2lon(x, z), e = t2lon(x + 1, z), n = t2lat(y, z), so = t2lat(y + 1, z);
  const x0 = (w - LON0) * M_LON - FLAT_R, x1 = (e - LON0) * M_LON + FLAT_R;
  const y0 = (so - LAT0) * M_LAT - FLAT_R, y1 = (n - LAT0) * M_LAT + FLAT_R;
  const ks = [];
  for (let k = 0; k < NS; k++) if (RX[k] >= x0 && RX[k] <= x1 && RY[k] >= y0 && RY[k] <= y1) ks.push(k);
  if (!ks.length) return null;

  const bmp = await createImageBitmap(new Blob([buf]), { colorSpaceConversion: 'none', premultiplyAlpha: 'none' });
  const S = bmp.width;
  const cv = new OffscreenCanvas(S, S);
  const ctx = cv.getContext('2d', { willReadFrequently: true });
  ctx.drawImage(bmp, 0, 0);
  const img = ctx.getImageData(0, 0, S, S), px = img.data;
  // Nearest route sample for every pixel within reach (stamped from the route side).
  const dist = new Float32Array(S * S).fill(Infinity), near = new Int32Array(S * S).fill(-1);
  const mpp = 40075016.7 * Math.cos(LAT0 * D2R) / Math.pow(2, z) / S;
  const reach = Math.ceil(FLAT_R / mpp) + 1;
  const pxOf = (lon, lat) => {
    const fx = ((lon + 180) / 360 * Math.pow(2, z) - x) * S;
    const r = lat * D2R;
    const fy = ((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * Math.pow(2, z) - y) * S;
    return [fx, fy];
  };
  for (const k of ks) {
    const [fx, fy] = pxOf(...toLngLat(RX[k], RY[k]));
    const i0 = Math.max(0, Math.floor(fx - reach)), i1 = Math.min(S - 1, Math.ceil(fx + reach));
    const j0 = Math.max(0, Math.floor(fy - reach)), j1 = Math.min(S - 1, Math.ceil(fy + reach));
    for (let j = j0; j <= j1; j++) {
      const dy = (j + 0.5 - fy) * mpp;
      for (let i = i0; i <= i1; i++) {
        const dx = (i + 0.5 - fx) * mpp, d = dx * dx + dy * dy, o = j * S + i;
        if (d < dist[o]) { dist[o] = d; near[o] = k; }
      }
    }
  }
  let touched = 0;
  for (let o = 0; o < S * S; o++) {
    if (near[o] < 0) continue;
    const d = Math.sqrt(dist[o]);
    if (d >= FLAT_R) continue;
    const q = o * 4;
    const h = px[q] * 256 + px[q + 1] + px[q + 2] / 256 - 32768;
    const road = ROAD[near[o]];
    const v = Math.round((lerp(h, road, flatWeight(d, h - road)) + 32768) * 256);
    px[q] = (v >> 16) & 255; px[q + 1] = (v >> 8) & 255; px[q + 2] = v & 255; px[q + 3] = 255;
    touched++;
  }
  if (!touched) return null;
  // MapLibre takes an ImageBitmap as-is: no PNG re-encode (that costs seconds a tile).
  return await createImageBitmap(img, { premultiplyAlpha: 'none', colorSpaceConversion: 'none' });
}

// ---- look: dark map or satellite ------------------------------------------

// Style layers that paint the ground; satellite imagery replaces them.
const GROUND_FILLS = ['water', 'landcover_ice_shelf', 'landcover_glacier', 'landuse_residential', 'landcover_wood',
  'landuse_park', 'aeroway-area', 'road_area_pier'];
const STYLE_ROADS = ['highway_path', 'highway_minor', 'highway_major_casing', 'highway_major_inner', 'highway_major_subtle',
  'highway_motorway_casing', 'highway_motorway_inner', 'highway_motorway_subtle', 'road_pier', 'waterway'];

const LOOKS = {
  dark: {
    building: ['#1d2230', '#2d3446'],
    // 4 canopy, 4 crown, 4 bush shades.
    trees: ['#142b1a', '#1a3420', '#203d25', '#17321f', '#2a4e2f', '#305836', '#37613b', '#2c5233',
      '#26402a', '#2d4a2c', '#344f2e', '#2a4630'],
    hillshade: 0.7,
    roads: 0.95,
    shadow: 0.6,
  },
  satellite: {
    building: ['#8d8f96', '#c2c4ca'],
    trees: ['#2c4a22', '#335328', '#3a5c2c', '#2f5130', '#3c6230', '#476f37', '#4d773c', '#426a35',
      '#4a6a35', '#55743a', '#5d7b3e', '#4f6f38'],
    hillshade: 0.2,
    roads: 0.88,
    shadow: 1.0,
  },
};

/** Colours as the light of the ride sees them: graded toward the sun and the fog. */
function tinted(colors, look) {
  if (!look) return colors;
  const sun = SceneFX.hex(look.sunHex), fog = SceneFX.hex(look.fogColor);
  return colors.map(c => {
    let v = SceneFX.mix(SceneFX.hex(c), SceneFX.mix(SceneFX.hex(c), sun, 0.5), look.gradeAmt);
    v = SceneFX.mix(v, fog, look.fog * 0.35);
    v = SceneFX.mix(v, SceneFX.hex('#0e1838'), look.night * 0.55);
    return SceneFX.toHex(v.map(x => x * (0.75 + 0.25 * look.bright)));
  });
}

function applyBase() {
  const sat = base === 'satellite';
  const look = LOOKS[base];
  const mid = rideLook();
  const vis = v => (v ? 'visible' : 'none');
  map.setLayoutProperty('satellite', 'visibility', vis(sat));
  for (const id of GROUND_FILLS.concat(STYLE_ROADS)) if (map.getLayer(id)) map.setLayoutProperty(id, 'visibility', vis(!sat));
  map.setPaintProperty('hillshade', 'hillshade-exaggeration', look.hillshade);
  const b = tinted(look.building, mid);
  map.setPaintProperty('building-3d', 'fill-extrusion-color',
    ['interpolate', ['linear'], ['coalesce', ['get', 'render_height'], 6], 0, b[0], 60, b[1]]);
  map.setPaintProperty('trees', 'fill-extrusion-color', treeColor(tinted(look.trees, mid)));
  for (const id of ['roads-tex-major', 'roads-tex-minor']) map.setPaintProperty(id, 'line-opacity', look.roads);
  map.setPaintProperty('building-shadows', 'fill-opacity', mid ? mid.shadow * look.shadow : 0);
  lastSkyKey = lastLightKey = lastNightKey = null;
  if (t !== undefined && CAM) setFrame(t);
}

function treeColor(c) {
  const m = ['match', ['+', ['*', ['get', 's'], 4], ['get', 'k']]];
  for (let i = 0; i < 11; i++) m.push(i, c[i]);
  m.push(c[11]);
  return m;
}

// ---- light of the day ----------------------------------------------------------

let FX = null;             // SceneFX context shared by the WebGL layers
let WEATHER = null;        // hourly weather rows, if they could be fetched
let clockShiftMs = 0;      // test hook: pretend the ride happened at another hour
let fogOverride = null;    // test hook
let lastSkyKey = null, lastLightKey = null;
const START_MS = SAMPLES.length ? SAMPLES[0][2] : Date.now();
// One dawn/dusk mood per ride (gold, rose, crimson, amber), stable for that ride.
let MOOD = window.SceneFX ? SceneFX.MOODS[Math.floor(START_MS / 864e5) % SceneFX.MOODS.length] : 'gold';

function lookAt(d) {
  return SceneFX.atmosphere(timeAt(d) + clockShiftMs, LAT0, LON0, { mood: MOOD, weather: WEATHER, fogOverride });
}
/** The look at the middle of the ride (for things set once: tints, shadows). */
function rideLook() { return window.SceneFX && TOTAL > 0 ? lookAt(TOTAL / 2) : null; }

function hexDim(h, k) { return SceneFX.toHex(SceneFX.hex(h).map(v => v * k)); }

/** Sky, fog and sunlight for this frame; only touches the style when something visibly changed. */
function updateLook(tt, d, zoom) {
  if (!FX) return;
  const look = lookAt(d);
  FX.look = look; FX.time = tt; FX.zoom = zoom; FX.base = base;
  try {
    const cl = map.transform.getCameraLngLat(), alt = map.transform.getCameraAltitude();
    FX.cam = [(cl.lng - LON0) * M_LON, (cl.lat - LAT0) * M_LAT, alt];
  } catch (e) { /* keep the last camera */ }
  const dark = base === 'dark';
  // Fog thickens with distance and as the camera pulls back; noon stays crisp.
  const zo = clamp((16.6 - zoom) / 3, 0, 1);
  const D = clamp(look.haze * 0.45 + look.fog * 0.85, 0, 1) * (0.45 + 0.55 * zo);
  const sky = {
    'sky-color': hexDim(look.zenith, dark ? 0.5 : 1),
    'horizon-color': hexDim(look.horizon, dark ? 0.7 : 1),
    'fog-color': hexDim(look.fogColor, dark ? 0.6 : 1),
    'fog-ground-blend': +lerp(0.92, 0.1, D).toFixed(3),
    'horizon-fog-blend': +lerp(0.35, 0.95, D).toFixed(3),
    'sky-horizon-blend': 0.6,
    'atmosphere-blend': 0.5,
  };
  const skyKey = JSON.stringify(sky);
  if (skyKey !== lastSkyKey) { lastSkyKey = skyKey; map.setSky(sky); }
  // Near-white light: MapLibre's extrusion shading adds a floor of the light
  // colour's complement, so a dim blue light turns trees brown and the arrow
  // black. The mood comes from the tints and the grade instead.
  const lightColor = SceneFX.toHex(SceneFX.mix(SceneFX.hex(look.sunHex), [1, 1, 1], 0.72));
  const light = { anchor: 'map', color: lightColor, intensity: +Math.max(0.25, look.light).toFixed(2),
    position: [1.15, Math.round(look.sun.az), Math.round(90 - clamp(look.sun.alt, 5, 85))] };
  const lightKey = JSON.stringify(light);
  if (lightKey !== lastLightKey) { lastLightKey = lightKey; map.setLight(light); }
  // Night: streetlights on, satellite photo dimmed and drained of colour.
  const nightKey = look.lamps.toFixed(2) + '/' + look.night.toFixed(2) + base;
  if (nightKey !== lastNightKey) {
    lastNightKey = nightKey;
    map.setGlobalStateProperty('lamps', +look.lamps.toFixed(2));
    map.setGlobalStateProperty('night', +look.night.toFixed(2));
    if (base === 'satellite') {
      map.setPaintProperty('satellite', 'raster-brightness-max', +(0.86 * (1 - 0.62 * look.night)).toFixed(3));
      map.setPaintProperty('satellite', 'raster-saturation', +(-0.12 - 0.45 * look.night).toFixed(3));
    }
  }
}
let lastNightKey = null;

// ---- road texture ----------------------------------------------------------

/**
 * Paints a tileable asphalt strip: grainy tarmac, white edge lines and, on
 * main roads, a dashed centre line. x runs along the road, y across it.
 */
function asphalt(marked) {
  const W = 128, H = 32, data = new Uint8Array(W * H * 4);
  let seed = marked ? 7 : 3;
  const rnd = () => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return seed / 0x7fffffff; };
  for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
    const i = (y * W + x) * 4;
    const grain = (rnd() - 0.5) * 22 + (rnd() < 0.04 ? 18 : 0);
    // Slightly darker wheel tracks.
    const track = (Math.abs(y - 9) < 3 || Math.abs(y - 23) < 3) ? -6 : 0;
    let r = 58 + grain + track, g = 60 + grain + track, b = 64 + grain + track;
    const edge = y <= 1 || y >= H - 2;
    const centre = marked && (y === 15 || y === 16) && x < 64;
    if (edge) { r = 200; g = 200; b = 196; }
    if (centre) { r = 236; g = 226; b = 196; }
    data[i] = clamp(r, 0, 255); data[i + 1] = clamp(g, 0, 255); data[i + 2] = clamp(b, 0, 255); data[i + 3] = 255;
  }
  return { width: W, height: H, data };
}

/** Line width (px) for a road `metres` wide, growing with zoom like the ground does. */
function roadWidth(metres) {
  const mpp = z => 40075016.7 * Math.cos(LAT0 * D2R) / (512 * Math.pow(2, z));
  return ['interpolate', ['exponential', 2], ['zoom'], 13, metres / mpp(13), 20, metres / mpp(20)];
}

/** Like roadWidth, but the width (m) depends on the feature's class. */
function roadWidthBy(byClass, fallback) {
  const mpp = z => 40075016.7 * Math.cos(LAT0 * D2R) / (512 * Math.pow(2, z));
  const at = z => {
    const m = ['match', ['get', 'class']];
    for (const [k, v] of Object.entries(byClass)) m.push(k, v / mpp(z));
    m.push(fallback / mpp(z));
    return m;
  };
  return ['interpolate', ['exponential', 2], ['zoom'], 11, at(11), 20, at(20)];
}

// ---- map setup -------------------------------------------------------------

function start() {
  if (LINE.length < 2) { Bridge.onError('This ride has too few GPS points to draw.'); return; }

  // Elevation, weather and plants load alongside the map; the scene waits for them.
  const weather = SceneFX.fetchWeather(START_MS, LAT0, LON0, m => Bridge.log(m))
    .then(rows => { WEATHER = rows; Bridge.log('weather: ' + (rows ? rows.length + ' hours' : 'none, using season rules')); });
  const elevation = loadElevation()
    .then(info => Bridge.log('elevation ' + JSON.stringify(info)))
    .catch(e => { ELEV = null; ROAD = null; Bridge.log('elevation unavailable, camera follows terrain: ' + e); });
  ELEVATION_READY = elevation;
  try { maplibregl.addProtocol('flatdem', flatDemTile); } catch (e) { /* already registered */ }

  map = new maplibregl.Map({
    container: 'map',
    center: LINE[0],
    zoom: 13,
    pitch: 45,
    maxPitch: 85,
    fadeDuration: 0,                      // no label fades: frames must be repeatable
    maxTileCacheSize: 300,                // the outro revisits the intro's tiles
    pixelRatio: Math.min(window.devicePixelRatio || 1, 2),
    attributionControl: { compact: true },
    canvasContextAttributes: { antialias: true, preserveDrawingBuffer: true },
  });
  // No style transitions: each paint change would otherwise keep the map
  // animating (and a render frame waiting) for 300 ms.
  map.setStyle(STYLE_URL, {
    transformStyle: (prev, next) => Object.assign({}, next, { transition: { duration: 0, delay: 0 } }),
  });

  map.on('error', e => Bridge.log('map error: ' + (e && e.error && e.error.message)));

  map.on('style.load', () => {
    const layers = map.getStyle().layers;
    const firstSymbol = (layers.find(l => l.type === 'symbol') || {}).id;
    const firstGround = (layers.find(l => l.type !== 'background') || {}).id;

    // Satellite imagery, hidden until chosen; sits under everything else.
    map.addSource('sat', { type: 'raster', tiles: [SAT_URL], tileSize: 256, maxzoom: 18, attribution: SAT_CREDIT });
    map.addLayer({ id: 'satellite', type: 'raster', source: 'sat', layout: { visibility: 'none' },
      paint: { 'raster-fade-duration': 0, 'raster-saturation': -0.12, 'raster-contrast': 0.08, 'raster-brightness-max': 0.86 } },
    firstGround);

    // Elevation: one source drives the 3D terrain, a second the hillshade
    // (MapLibre advises separate sources). z13 is plenty for hills and
    // fetches far fewer tiles than z15.
    // Through 'flatdem' so the road is cut in; z15 (about 9 m terrain mesh)
    // so the flat bench and the cuttings beside it actually show.
    const dem = { type: 'raster-dem', tiles: ['flatdem://{z}/{x}/{y}'], encoding: 'terrarium', tileSize: 256, maxzoom: 15,
      attribution: 'Terrain: <a href="https://registry.opendata.aws/terrain-tiles/">AWS Terrain Tiles</a>' };
    map.addSource('dem', dem);
    map.addSource('dem-shade', Object.assign({}, dem, { maxzoom: 15 }));
    map.setTerrain({ source: 'dem', exaggeration: EXAGGERATION });

    map.addLayer({
      id: 'hillshade', type: 'hillshade', source: 'dem-shade',
      paint: {
        'hillshade-shadow-color': '#000000',
        'hillshade-highlight-color': '#4d576d',
        'hillshade-accent-color': '#1b1f27',
        'hillshade-exaggeration': 0.7,
      },
    }, firstSymbol);

    // Textured roads (close up only; the style's own lines cover the overview).
    map.addImage('asphalt', asphalt(false));
    map.addImage('asphalt-marked', asphalt(true));
    const roadFilter = classes => ['all', ['match', ['get', 'class'], classes, true, false],
      ['!=', ['get', 'brunnel'], 'tunnel'], ['match', ['geometry-type'], ['LineString', 'MultiLineString'], true, false]];
    map.addLayer({ id: 'roads-tex-minor', type: 'line', source: 'openmaptiles', 'source-layer': 'transportation', minzoom: 13.5,
      filter: roadFilter(['minor', 'service', 'track']), layout: { 'line-cap': 'round', 'line-join': 'round' },
      paint: { 'line-pattern': 'asphalt', 'line-width': roadWidth(6), 'line-opacity': 0.95 } }, firstSymbol);
    map.addLayer({ id: 'roads-tex-major', type: 'line', source: 'openmaptiles', 'source-layer': 'transportation', minzoom: 13.5,
      filter: roadFilter(['motorway', 'trunk', 'primary', 'secondary', 'tertiary']), layout: { 'line-cap': 'round', 'line-join': 'round' },
      paint: { 'line-pattern': 'asphalt-marked', 'line-width': roadWidth(10), 'line-opacity': 0.95 } }, firstSymbol);

    // Rivers and streams, drawn as water on the ground.
    map.addLayer({ id: 'waterway-fx', type: 'line', source: 'openmaptiles', 'source-layer': 'waterway', minzoom: 11,
      filter: ['match', ['get', 'class'], ['river', 'canal', 'stream'], true, false],
      layout: { 'line-cap': 'round', 'line-join': 'round' },
      paint: { 'line-color': '#2f6e8e', 'line-opacity': 0.8,
        'line-width': roadWidthBy({ river: 18 }, 5) } }, 'roads-tex-minor');

    // Building shadows on the ground, cast away from the sun.
    map.addSource('shadows', { type: 'geojson', data: { type: 'FeatureCollection', features: [] }, maxzoom: 16 });
    map.addLayer({ id: 'building-shadows', type: 'fill', source: 'shadows', minzoom: 13,
      paint: { 'fill-color': '#04060a', 'fill-opacity': 0 } }, firstSymbol);

    // Real 3D buildings from the OpenMapTiles building heights, replacing the flat ones.
    if (map.getLayer('building')) map.setLayoutProperty('building', 'visibility', 'none');
    map.addLayer({
      id: 'building-3d', type: 'fill-extrusion', source: 'openmaptiles', 'source-layer': 'building', minzoom: 14,
      paint: {
        'fill-extrusion-color': ['interpolate', ['linear'], ['coalesce', ['get', 'render_height'], 6], 0, '#1d2230', 60, '#2d3446'],
        'fill-extrusion-height': ['coalesce', ['get', 'render_height'], 6],
        'fill-extrusion-base': ['coalesce', ['get', 'render_min_height'], 0],
        'fill-extrusion-opacity': 0.9,
      },
    }, firstSymbol);

    // Trees and bushes, grown from the map's green areas and the satellite photo.
    map.addSource('trees', { type: 'geojson', data: { type: 'FeatureCollection', features: [] }, maxzoom: 16, buffer: 32 });
    map.addLayer({
      id: 'trees', type: 'fill-extrusion', source: 'trees', minzoom: 13,
      paint: {
        'fill-extrusion-color': treeColor(LOOKS.dark.trees),
        'fill-extrusion-height': ['get', 'h'],
        'fill-extrusion-base': ['get', 'b'],
        'fill-extrusion-opacity': 1,
        'fill-extrusion-vertical-gradient': true,
      },
    }, firstSymbol);
    FX = SceneFX.makeContext([LON0, LAT0]);
    FX.seed = (START_MS / 1000 % 997) / 997;
    FX.wind = FX.seed * Math.PI * 2;
    treesReady = Promise.all([elevation, weather]).then(() => growScene());

    // The route. lineMetrics gives line-progress, which the glow/heat gradients run on.
    map.addSource('route', {
      type: 'geojson', lineMetrics: true,
      data: { type: 'Feature', properties: {}, geometry: { type: 'LineString', coordinates: DISPLAY.coords } },
    });
    const round = { 'line-cap': 'round', 'line-join': 'round' };
    const zw = (far, near) => ['interpolate', ['linear'], ['zoom'], 11, far, 16, near];
    // Night: a deep blue layer over the ground (not the sky, lights or route),
    // fading in gradually after sunset.
    map.setGlobalStateProperty('night', 0);
    {
      const lons = LINE.map(c => c[0]), lats = LINE.map(c => c[1]);
      const w = Math.min(...lons) - 0.3, e = Math.max(...lons) + 0.3, so = Math.min(...lats) - 0.3, n = Math.max(...lats) + 0.3;
      map.addSource('night', { type: 'geojson', data: { type: 'Feature', properties: {},
        geometry: { type: 'Polygon', coordinates: [[[w, so], [e, so], [e, n], [w, n], [w, so]]] } } });
      map.addLayer({ id: 'night-ground', type: 'fill', source: 'night',
        paint: { 'fill-color': '#0a1438', 'fill-opacity': ['*', 0.62, ['number', ['global-state', 'night'], 0]] } },
      firstSymbol); // under the labels, lamps and route
    }

    // Streetlights: a warm (or cool LED) pool of light on the road and the lamp itself.
    map.setGlobalStateProperty('lamps', 0);
    map.setGlobalStateProperty('streak', 0);
    const mpp = z => 40075016.7 * Math.cos(LAT0 * D2R) / (512 * Math.pow(2, z));
    const poolR = z => ['case', ['==', ['get', 'j'], 1], 20 / mpp(z), 14 / mpp(z)];
    map.addSource('lamps', { type: 'geojson', data: { type: 'FeatureCollection', features: [] }, maxzoom: 16 });
    map.addLayer({ id: 'lamp-pool', type: 'circle', source: 'lamps', minzoom: 12.5,
      paint: {
        'circle-radius': ['interpolate', ['exponential', 2], ['zoom'], 12, poolR(12), 20, poolR(20)],
        'circle-color': ['case', ['==', ['get', 'w'], 1], '#ffb066', '#dce6ff'],
        'circle-blur': 1, 'circle-pitch-alignment': 'map',
        'circle-opacity': ['*', 0.6, ['number', ['global-state', 'lamps'], 0]],
      } });
    map.addLayer({ id: 'lamp-head', type: 'circle', source: 'lamps', minzoom: 13,
      paint: {
        'circle-radius': ['interpolate', ['linear'], ['zoom'], 13, 1.2, 17, 3.4],
        'circle-color': ['case', ['==', ['get', 'w'], 1], '#ffe2b8', '#f2f6ff'],
        'circle-blur': 0.5,
        'circle-opacity': ['number', ['global-state', 'lamps'], 0],
      } });

    map.addLayer({ id: 'route-base', type: 'line', source: 'route', layout: round,
      paint: { 'line-color': '#7a4a24', 'line-width': zw(2, 3), 'line-opacity': 0.8 } });
    // The wide soft bloom is a trail of blurred dots rather than a blurred
    // line: a line that wide folds over itself in hairpins and throws spikes.
    map.setGlobalStateProperty('progress', 0);
    map.setGlobalStateProperty('heat', false);
    const bloom = [];
    for (let m = 0, total = DISPLAY.cum[NS - 1]; m <= total; m += 6) {
      const f = total > 0 ? m / total : 0;
      bloom.push({ type: 'Feature', properties: { f, c: HEAT[Math.round(f * HEAT_N)] },
        geometry: { type: 'Point', coordinates: displayPointAt(f * TOTAL) } });
    }
    map.addSource('bloom', { type: 'geojson', data: { type: 'FeatureCollection', features: bloom } });
    map.addLayer({ id: 'route-bloom', type: 'circle', source: 'bloom',
      filter: ['<=', ['get', 'f'], ['number', ['global-state', 'progress'], 0]],
      paint: {
        'circle-radius': ['interpolate', ['exponential', 2], ['zoom'], 11, 5, 16, 30, 18, 75],
        'circle-blur': 1,
        'circle-opacity': 0.22,
        'circle-color': ['case', ['boolean', ['global-state', 'heat'], false], ['get', 'c'], BLOOM],
        'circle-pitch-alignment': 'map',
      } });
    map.addLayer({ id: 'route-glow-outer', type: 'line', source: 'route', layout: round,
      paint: { 'line-width': zw(10, 20), 'line-blur': zw(4, 8), 'line-opacity': 0.8, 'line-gradient': gradient('outer', 0) } });
    map.addLayer({ id: 'route-glow', type: 'line', source: 'route', layout: round,
      paint: { 'line-width': zw(5, 12), 'line-blur': zw(2, 4), 'line-opacity': 1, 'line-gradient': gradient('glow', 0) } });
    map.addLayer({ id: 'route-core', type: 'line', source: 'route', layout: round,
      paint: { 'line-width': zw(2, 4.5), 'line-gradient': gradient('core', 0) } });

    // Light streaks behind the rider when fast: a pair of red tail-light trails.
    map.addSource('streak', { type: 'geojson', lineMetrics: true, data: { type: 'FeatureCollection', features: [] } });
    const trail = ['interpolate', ['linear'], ['line-progress'], 0, 'rgba(255,25,15,0)', 0.55, 'rgba(255,35,25,0.5)', 1, 'rgba(255,110,90,1)'];
    const streakOpacity = ['number', ['global-state', 'streak'], 0];
    map.addLayer({ id: 'streak-glow', type: 'line', source: 'streak', layout: round,
      paint: { 'line-width': zw(8, 16), 'line-blur': zw(4, 8), 'line-gradient': trail, 'line-opacity': ['*', 0.6, streakOpacity] } });
    for (const [id, off] of [['streak-l', -4], ['streak-r', 4]]) {
      map.addLayer({ id, type: 'line', source: 'streak', layout: round,
        paint: { 'line-width': zw(1.5, 2.6), 'line-offset': off, 'line-gradient': trail, 'line-opacity': streakOpacity } });
    }

    // Where you crawled: a heat layer of slow samples, placed on the snapped road.
    const slow = SAMPLES.filter(s => s[1] < 12 && s[0] > 80 && s[0] < TOTAL - 80)
      .map(s => ({ type: 'Feature', properties: { w: (12 - s[1]) / 12 }, geometry: { type: 'Point', coordinates: displayPointAt(s[0]) } }));
    map.addSource('slow', { type: 'geojson', data: { type: 'FeatureCollection', features: slow } });
    map.addLayer({
      id: 'slow-heat', type: 'heatmap', source: 'slow', layout: { visibility: 'none' },
      paint: {
        'heatmap-weight': ['get', 'w'],
        'heatmap-intensity': ['interpolate', ['linear'], ['zoom'], 11, 0.6, 17, 2.2],
        'heatmap-radius': ['interpolate', ['linear'], ['zoom'], 11, 10, 17, 42],
        'heatmap-opacity': 0.75,
        'heatmap-color': ['interpolate', ['linear'], ['heatmap-density'],
          0, 'rgba(229,56,59,0)', 0.25, 'rgba(229,56,59,0.45)', 0.6, 'rgba(247,127,0,0.75)', 1, 'rgba(252,191,73,0.95)'],
      },
    }, 'route-base');

    // The rider: a lit 3D arrow and a soft halo on the road.
    map.addSource('rider', { type: 'geojson', data: { type: 'FeatureCollection', features: [] } });
    map.addLayer({ id: 'rider-halo', type: 'circle', source: 'rider', filter: ['==', ['get', 'kind'], 'halo'],
      paint: { 'circle-radius': 32, 'circle-color': ORANGE, 'circle-opacity': 0.6, 'circle-blur': 1,
        'circle-pitch-alignment': 'map' } });
    map.addLayer({ id: 'rider-arrow', type: 'fill-extrusion', source: 'rider', filter: ['==', ['get', 'kind'], 'arrow'],
      paint: { 'fill-extrusion-color': ORANGE, 'fill-extrusion-height': 6, 'fill-extrusion-base': 1, 'fill-extrusion-opacity': 1 } });

    // Last of all: sun glow, distance fog and the colour grade over the whole frame.
    map.addLayer(SceneFX.postLayer(FX));

    elevation.then(() => {
      if (ELEV) map.setCenterClampedToGround(false);
      buildCameraTable();
      // Overview: the whole ride framed, viewed from the side it heads away from.
      const lons = LINE.map(c => c[0]), lats = LINE.map(c => c[1]);
      const bounds = [[Math.min(...lons), Math.min(...lats)], [Math.max(...lons), Math.max(...lats)]];
      const startHeading = ((sample(gauss(HEAD, 40), 40) % 360) + 360) % 360;
      const fit = map.cameraForBounds(bounds, { padding: 70, bearing: startHeading, pitch: 52 }) ||
        { center: LINE[0], zoom: 13 };
      const c = fit.center.toArray ? fit.center.toArray() : [fit.center.lng, fit.center.lat];
      let meanElev = 0;
      if (ELEV) { for (let k = 0; k < NS; k++) meanElev += ELEV[k]; meanElev /= NS; }
      overview = { center: c, zoom: Math.min(fit.zoom - 0.2, 15.5), pitch: 52, bearing: startHeading,
        elevation: meanElev * EXAGGERATION };

      setFrame(0);
      Promise.race([treesReady, new Promise(r => setTimeout(r, 12000))]).then(() => {
        map.once('idle', () => {
          const mid = rideLook();
          Bridge.onReady(JSON.stringify({ film: FILM, totalKm: +(TOTAL / 1000).toFixed(2), slowSpots: slow.length,
            plants: treeCount, elevation: !!ELEV, mood: MOOD,
            sun: mid && { alt: Math.round(mid.sun.alt), az: Math.round(mid.sun.az) },
            fog: mid && +mid.fog.toFixed(2), cloud: mid && +mid.cloud.toFixed(2) }));
          pushState(true);
        });
        map.triggerRepaint();
      });
    });
  });
}

/** Plants, water, shadows and clouds: everything grown from map data around the route. */
async function growScene() {
  try {
    const src = map.getStyle().sources.openmaptiles;
    let tiles = src.tiles;
    if (!tiles && src.url) tiles = (await (await fetch(src.url)).json()).tiles;
    if (!tiles || !tiles.length || !window.Vegetation) return;
    const started = performance.now();
    const res = await Vegetation.grow(LINE, tiles[0], { radius: 320, satUrl: SAT_URL, treeCap: 60000, bushCap: 40000,
      log: m => Bridge.log(m) });
    map.getSource('trees').setData(res.geojson);
    treeCount = res.trees + res.bushes;
    const mid = rideLook();
    BUILDINGS = res.buildings;
    refreshShadows();
    map.getSource('lamps').setData({ type: 'FeatureCollection', features: res.lights.map(l =>
      ({ type: 'Feature', properties: { j: l.j, w: l.warm }, geometry: { type: 'Point', coordinates: [l.lon, l.lat] } })) });
    if (ELEV_AT) {
      if (res.water.length || res.rivers.length) {
        map.addLayer(SceneFX.waterLayer(FX, res.water, ELEV_AT, EXAGGERATION, res.rivers, Math.floor(START_MS / 1000)), 'trees');
        // The wide water bands replace the thin draped river lines.
        if (res.rivers.length) map.setLayoutProperty('waterway-fx', 'visibility', 'none');
      }
      const traffic = SceneFX.trafficLayer(FX, res.roads, ELEV_AT, EXAGGERATION, keepsLeft(LON0, LAT0), Math.floor(START_MS / 1000) + 3,
        res.junctions);
      map.addLayer(traffic, 'post-fx');
      Bridge.log('traffic: ' + traffic.count + ' vehicles on ' + res.roads.length + ' roads, ' + res.junctions.length +
        ' junctions, ' + res.lights.length + ' streetlights, ' + res.rivers.length + ' river lines');
      const clouds = SceneFX.cloudLayer(FX, AREA, ELEV_AT, EXAGGERATION, mid ? mid.cloud : 0.35, Math.floor(START_MS / 1000));
      map.addLayer(clouds, 'post-fx');
      Bridge.log('clouds: ' + clouds.clusters + ' clusters');
    }
    applyBase();
    Bridge.log('scene: ' + res.masses + ' green masses from ' + res.trees + ' trees, ' + res.bushes + ' bushes (' + res.fromMap + ' from map, ' +
      res.fromSatellite + ' from satellite), ' + res.water.length + ' water, ' + res.buildings.length +
      ' buildings, ' + res.tiles + ' tiles in ' + Math.round(performance.now() - started) + ' ms');
  } catch (e) {
    Bridge.log('scene extras unavailable: ' + e + ' ' + (e && e.stack));
  }
}

try { start(); } catch (e) { Bridge.onError('3D map failed to start: ' + e); }
