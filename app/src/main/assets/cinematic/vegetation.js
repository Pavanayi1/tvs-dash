/*
 * Plants, water and building footprints for the cinematic 3D replay (PROTOTYPE).
 *
 * MapLibre has no 3D trees, so we grow our own. We read the same
 * OpenStreetMap vector tiles the map uses (woods, parks, orchards, scrub,
 * grass), and the satellite photo (green, lumpy-textured pixels: crowns and
 * hedges the map doesn't record). Then we scatter stylised low-poly trees and
 * bushes there on a jittered grid, keeping them off roads, buildings and water.
 * The same pass returns water polygons (for the water shader) and building
 * footprints (for sun shadows).
 *
 * Everything is deterministic: the same ride always grows the same plants, so
 * live playback and the rendered video match.
 */
'use strict';

(function (root) {
  // ---- minimal Mapbox Vector Tile (protobuf) reader ------------------------

  function Pbf(buf) { this.buf = buf; this.pos = 0; this.len = buf.length; }
  Pbf.prototype.varint = function () {
    const b = this.buf; let val = 0, shift = 0, byte;
    do {
      byte = b[this.pos++];
      val += (byte & 0x7f) * Math.pow(2, shift);
      shift += 7;
    } while (byte >= 0x80);
    return val;
  };
  Pbf.prototype.skip = function (type) {
    if (type === 0) this.varint();
    else if (type === 1) this.pos += 8;
    else if (type === 2) this.pos += this.varint();
    else if (type === 5) this.pos += 4;
    else throw new Error('bad wire type ' + type);
  };
  Pbf.prototype.string = function () {
    const n = this.varint(), s = this.pos; this.pos += n;
    return new TextDecoder().decode(this.buf.subarray(s, s + n));
  };
  Pbf.prototype.packed = function () {
    const n = this.varint(), end = this.pos + n, out = [];
    while (this.pos < end) out.push(this.varint());
    return out;
  };

  function readValue(p) {
    const n = p.varint(), end = p.pos + n;
    let v = null;
    while (p.pos < end) {
      const tag = p.varint(), f = tag >> 3, t = tag & 7;
      if (f === 1) v = p.string();
      else if (f === 2) { v = new DataView(p.buf.buffer, p.buf.byteOffset + p.pos, 4).getFloat32(0, true); p.pos += 4; }
      else if (f === 3) { v = new DataView(p.buf.buffer, p.buf.byteOffset + p.pos, 8).getFloat64(0, true); p.pos += 8; }
      else if (f === 4 || f === 5) v = p.varint();
      else if (f === 6) { const z = p.varint(); v = (z % 2) ? -(z + 1) / 2 : z / 2; }
      else if (f === 7) v = !!p.varint();
      else p.skip(t);
    }
    return v;
  }

  /** Geometry commands to rings/lines of [x, y] in tile units. */
  function decodeGeometry(cmds) {
    const parts = []; let cur = null, x = 0, y = 0, i = 0;
    while (i < cmds.length) {
      const c = cmds[i++], id = c & 7, count = c >> 3;
      if (id === 1 || id === 2) {
        for (let k = 0; k < count; k++) {
          const dx = cmds[i++], dy = cmds[i++];
          x += (dx >> 1) ^ (-(dx & 1)); y += (dy >> 1) ^ (-(dy & 1));
          if (id === 1) { cur = []; parts.push(cur); }
          cur.push([x, y]);
        }
      } else if (id === 7 && cur && cur.length) {
        cur.push(cur[0]);
      }
    }
    return parts;
  }

  /** Decodes the named layers of a tile: {layer: {extent, features: [{type, props, parts}]}}. */
  function decodeTile(bytes, wanted) {
    const p = new Pbf(bytes), out = {};
    while (p.pos < p.len) {
      const tag = p.varint();
      if ((tag >> 3) !== 3) { p.skip(tag & 7); continue; }
      const n = p.varint(), end = p.pos + n;
      let name = '', extent = 4096; const keys = [], values = [], raw = [];
      while (p.pos < end) {
        const t = p.varint(), f = t >> 3;
        if (f === 1) name = p.string();
        else if (f === 2) { const s = p.varint(); raw.push([p.pos, p.pos + s]); p.pos += s; }
        else if (f === 3) keys.push(p.string());
        else if (f === 4) values.push(readValue(p));
        else if (f === 5) extent = p.varint();
        else p.skip(t & 7);
      }
      p.pos = end;
      if (!wanted.includes(name)) continue;
      const features = raw.map(([s, e]) => {
        const fp = new Pbf(bytes.subarray(s, e));
        let type = 0, tags = [], geom = [];
        while (fp.pos < fp.len) {
          const t = fp.varint(), f = t >> 3;
          if (f === 2) tags = fp.packed();
          else if (f === 3) type = fp.varint();
          else if (f === 4) geom = fp.packed();
          else fp.skip(t & 7);
        }
        const props = {};
        for (let k = 0; k + 1 < tags.length; k += 2) props[keys[tags[k]]] = values[tags[k + 1]];
        return { type, props, parts: decodeGeometry(geom) };
      });
      out[name] = { extent, features };
    }
    return out;
  }

  // ---- placement -----------------------------------------------------------

  const TILE_Z = 14;
  const SAT_Z = 16;

  // How each kind of mapped green area is planted: grid spacing (m), share of
  // grid points that get a plant, and what grows there.
  function plantingFor(layer, props) {
    const c = props.class, s = props.subclass;
    if (layer === 'landcover') {
      if (c === 'wood' || s === 'forest' || s === 'wood') return { spacing: 10, keep: 0.9, kind: 'tree', hMin: 9, hMax: 18, bush: 0.25 };
      if (s === 'orchard' || s === 'plant_nursery') return { spacing: 9, keep: 0.9, kind: 'tree', hMin: 4, hMax: 7, bush: 0 };
      if (s === 'park' || s === 'garden' || s === 'recreation_ground' || s === 'village_green')
        return { spacing: 14, keep: 0.5, kind: 'tree', hMin: 8, hMax: 16, bush: 0.6 };
      if (c === 'scrub' || s === 'scrub' || s === 'heath' || s === 'shrubbery') return { spacing: 9, keep: 0.55, kind: 'bush', bush: 1 };
      if (s === 'grassland' || s === 'meadow' || s === 'grass') return { spacing: 16, keep: 0.25, kind: 'bush', bush: 1 };
      return null;
    }
    if (layer === 'landuse') {
      if (c === 'park') return { spacing: 14, keep: 0.5, kind: 'tree', hMin: 8, hMax: 16, bush: 0.6 };
      if (c === 'cemetery') return { spacing: 18, keep: 0.3, kind: 'tree', hMin: 7, hMax: 12, bush: 0.3 };
      return null;
    }
    return null;
  }

  // Road half-widths (m) plus a verge, for keeping plants off the tarmac.
  const ROAD_CLEAR = { motorway: 16, trunk: 14, primary: 12, secondary: 10, tertiary: 9, minor: 7,
    service: 5, track: 4, path: 2.5, raceway: 10, busway: 8, bus_guideway: 6 };

  function hash(a, b, salt) {
    let h = (a * 374761393 + b * 668265263 + salt * 2147483647) | 0;
    h = (h ^ (h >>> 13)) * 1274126177 | 0;
    h ^= h >>> 16;
    return (h >>> 0) / 4294967296;
  }

  function insideRings(rings, x, y) {
    let inside = false;
    for (const r of rings) {
      for (let i = 0, j = r.length - 1; i < r.length; j = i++) {
        const xi = r[i][0], yi = r[i][1], xj = r[j][0], yj = r[j][1];
        if ((yi > y) !== (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside;
      }
    }
    return inside;
  }

  /** Sutherland-Hodgman clip of a ring to the tile square (drops the overlap buffer). */
  function clipRing(ring, size) {
    let pts = ring;
    const edges = [[0, 0, 1], [0, size, -1], [1, 0, 1], [1, size, -1]]; // [axis, value, keep-side sign]
    for (const [ax, v, sg] of edges) {
      if (!pts.length) break;
      const out = [];
      for (let i = 0; i < pts.length; i++) {
        const a = pts[i], b = pts[(i + 1) % pts.length];
        const ina = (a[ax] - v) * sg >= 0, inb = (b[ax] - v) * sg >= 0;
        if (ina) out.push(a);
        if (ina !== inb) {
          const u = (v - a[ax]) / (b[ax] - a[ax]);
          out.push([a[0] + (b[0] - a[0]) * u, a[1] + (b[1] - a[1]) * u]);
        }
      }
      pts = out;
    }
    return pts;
  }

  function tile2lon(x, z) { return x / Math.pow(2, z) * 360 - 180; }
  function tile2lat(y, z) { const n = Math.PI - 2 * Math.PI * y / Math.pow(2, z); return 180 / Math.PI * Math.atan(Math.sinh(n)); }
  function lon2tile(lon, z) { return (lon + 180) / 360 * Math.pow(2, z); }
  function lat2tile(lat, z) { const r = lat * Math.PI / 180; return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * Math.pow(2, z); }

  /** "Within radius of the route" test on a 50 m grid, plus the tiles that touch it at zoom z. */
  function corridor(route, radius, z) {
    const lat0 = route[0][1];
    const mLat = 110540, mLon = 111320 * Math.cos(lat0 * Math.PI / 180);
    const CELL = 50, reach = Math.ceil(radius / CELL);
    const mask = new Set();
    const tiles = new Set();
    let last = null;
    for (const [lon, lat] of route) {
      const x = (lon - route[0][0]) * mLon, y = (lat - lat0) * mLat;
      if (last && Math.hypot(x - last[0], y - last[1]) < 25) continue;
      last = [x, y];
      const cx = Math.floor(x / CELL), cy = Math.floor(y / CELL);
      for (let i = -reach; i <= reach; i++) for (let j = -reach; j <= reach; j++) {
        if ((i * i + j * j) * CELL * CELL > (radius + CELL) * (radius + CELL)) continue;
        mask.add((cx + i) * 100003 + (cy + j));
      }
      for (const [dx, dy] of [[0, 0], [radius, 0], [-radius, 0], [0, radius], [0, -radius]]) {
        tiles.add(Math.floor(lon2tile(lon + dx / mLon, z)) + '/' + Math.floor(lat2tile(lat + dy / mLat, z)));
      }
    }
    const near = (lon, lat) => mask.has(Math.floor((lon - route[0][0]) * mLon / CELL) * 100003 + Math.floor((lat - lat0) * mLat / CELL));
    return { tiles: [...tiles].map(s => s.split('/').map(Number)), near };
  }

  /** Fills a polygon's rings (even-odd) into a grid with value v. */
  function fillRings(grid, G, cellU, rings, v) {
    let minY = Infinity, maxY = -Infinity;
    for (const r of rings) for (const p of r) { if (p[1] < minY) minY = p[1]; if (p[1] > maxY) maxY = p[1]; }
    const gy0 = Math.max(0, Math.floor(minY / cellU)), gy1 = Math.min(G - 1, Math.floor(maxY / cellU));
    for (let gy = gy0; gy <= gy1; gy++) {
      const y = (gy + 0.5) * cellU, xs = [];
      for (const r of rings) for (let i = 0, j = r.length - 1; i < r.length; j = i++) {
        const a = r[i], b = r[j];
        if ((a[1] > y) !== (b[1] > y)) xs.push(a[0] + (b[0] - a[0]) * (y - a[1]) / (b[1] - a[1]));
      }
      xs.sort((p, q) => p - q);
      for (let k = 0; k + 1 < xs.length; k += 2) {
        const gx0 = Math.max(0, Math.ceil(xs[k] / cellU - 0.5)), gx1 = Math.min(G - 1, Math.floor(xs[k + 1] / cellU - 0.5));
        for (let gx = gx0; gx <= gx1; gx++) grid[gy * G + gx] = v;
      }
    }
  }

  // Streetlights per road class: spacing (m) and the share of spots that get a lamp.
  // Small streets get very few: a lamp now and then, not a lit avenue.
  const LAMPS = { motorway: [45, 0.8], trunk: [40, 0.8], primary: [38, 0.75], secondary: [44, 0.55], tertiary: [60, 0.3], minor: [90, 0.08] };
  // Vehicles per km per direction, by road class: main roads busy, back streets nearly empty.
  const TRAFFIC = { motorway: 9, trunk: 8, primary: 6, secondary: 3.5, tertiary: 1.5, minor: 0.3 };
  // How many vehicles queue at a junction, by the biggest road meeting there.
  const JUNCTION_Q = { motorway: 7, trunk: 7, primary: 6, secondary: 4, tertiary: 2, minor: 0.6 };
  // Rivers and streams are drawn this wide (m) whatever the map says: the
  // mapped line is often off the real channel, so a generous band covers both banks.
  const RIVER_W = { river: 48, canal: 26, stream: 12, drain: 7, ditch: 6 };

  /** Cuts a polyline to the tile square (drops the overlap buffer), as runs of points. */
  function clipLine(line, size) {
    const runs = []; let run = null;
    for (let i = 1; i < line.length; i++) {
      let [x0, y0] = line[i - 1], [x1, y1] = line[i];
      // Liang-Barsky against [0, size] x [0, size].
      let t0 = 0, t1 = 1; const dx = x1 - x0, dy = y1 - y0; let ok = true;
      for (const [p, q] of [[-dx, x0], [dx, size - x0], [-dy, y0], [dy, size - y0]]) {
        if (p === 0) { if (q < 0) { ok = false; break; } continue; }
        const r = q / p;
        if (p < 0) { if (r > t1) { ok = false; break; } if (r > t0) t0 = r; } else { if (r < t0) { ok = false; break; } if (r < t1) t1 = r; }
      }
      if (!ok) { run = null; continue; }
      const a = [x0 + dx * t0, y0 + dy * t0], b = [x0 + dx * t1, y0 + dy * t1];
      if (!run || t0 > 0) { run = [a]; runs.push(run); }
      run.push(b);
      if (t1 < 1) run = null;
    }
    return runs.filter(r => r.length >= 2);
  }

  /**
   * Roads near the route, for traffic, and streetlights: along streets every
   * ~40 m on alternating sides, plus a cluster at each junction.
   */
  function roadsAndLights(tr, extent, metresPerUnit, toLL, near, tx, ty) {
    const roads = [], lights = [], junctions = [];
    if (!tr) return { roads, lights, junctions };
    const salt = tx * 4099 + ty * 13;
    const vertexOwners = new Map();
    tr.features.forEach((f, fi) => {
      if (f.type !== 2 || f.props.brunnel === 'tunnel') return;
      const cls = f.props.class;
      if (!LAMPS[cls] && !TRAFFIC[cls]) return;
      for (const raw of f.parts) {
        for (const run of clipLine(raw, extent)) {
          const ll = run.map(p => toLL(p[0], p[1]));
          if (!ll.some(p => near(p[0], p[1]))) continue;
          if (TRAFFIC[cls]) roads.push({ cls, oneway: f.props.oneway || 0, coords: ll, perKm: TRAFFIC[cls] });
          run.forEach((p, i) => {
            const key = Math.round(p[0] / (2 / metresPerUnit)) * 100003 + Math.round(p[1] / (2 / metresPerUnit));
            const v = vertexOwners.get(key) || { owners: new Set(), interior: false };
            v.owners.add(fi);
            if (i > 0 && i < run.length - 1) v.interior = true;
            vertexOwners.set(key, v);
          });
          const lamp = LAMPS[cls];
          if (!lamp) continue;
          const step = lamp[0] / metresPerUnit, side = 7 / metresPerUnit;
          let carry = step * hash(fi, run.length, salt), k = 0;
          for (let i = 1; i < run.length; i++) {
            const [x0, y0] = run[i - 1], [x1, y1] = run[i];
            const len = Math.hypot(x1 - x0, y1 - y0);
            if (!len) continue;
            const ux = (x1 - x0) / len, uy = (y1 - y0) / len;
            for (let d = carry; d < len; d += step, k++) {
              if (hash(fi * 31 + k, i, salt) > lamp[1]) continue;
              const sgn = k % 2 ? 1 : -1;
              const x = x0 + ux * d - uy * side * sgn, y = y0 + uy * d + ux * side * sgn;
              const [lon, lat] = toLL(x, y);
              if (near(lon, lat)) lights.push({ lon, lat, j: 0, warm: hash(k, fi, salt + 9) < 0.7 ? 1 : 0 });
            }
            carry = (carry - len) % step; if (carry < 0) carry += step;
          }
        }
      }
    });
    // Junctions: vertices shared by two or more roads get a little cluster of lamps.
    // A real junction: three or more roads meet, or one road runs through another's end.
    // (Two pieces of one street joined end to end don't count.)
    // Junction lamps and queues scale with the biggest roads meeting there:
    // a main crossing is lit and busy, two lanes meeting gets little or nothing.
    for (const [key, v] of vertexOwners) {
      if (v.owners.size < 2 || (v.owners.size === 2 && !v.interior)) continue;
      const gx = Math.floor(key / 100003), gy = key - gx * 100003;
      const x = gx * 2 / metresPerUnit, y = gy * 2 / metresPerUnit;
      const qs = [...v.owners].map(fi => JUNCTION_Q[tr.features[fi].props.class] || 0).sort((a, b) => b - a);
      const q = qs[0] + 0.5 * (qs[1] || 0);
      const [jlon, jlat] = toLL(x, y);
      if (q > 0 && near(jlon, jlat)) junctions.push({ lon: jlon, lat: jlat, q });
      const nLamps = qs[0] >= 4 ? 3 : qs[0] >= 2 ? 1 : (hash(gx, gy, salt + 17) < 0.2 ? 1 : 0);
      for (let k = 0; k < nLamps; k++) {
        const a = hash(gx, gy + k, salt) * Math.PI * 2, r = (9 + 5 * hash(gy, gx + k, salt)) / metresPerUnit;
        const [lon, lat] = toLL(x + Math.cos(a) * r, y + Math.sin(a) * r);
        if (near(lon, lat)) lights.push({ lon, lat, j: 1, warm: 1 });
      }
    }
    return { roads, lights, junctions };
  }

  /**
   * One decoded z14 tile: plants in mapped green areas, a 4 m "blocked" raster
   * (1 = road, 2 = building, 3 = water) for later checks, water polygons and
   * building footprints (clipped to the tile so neighbours don't double up).
   */
  function processTile(layers, tx, ty, near, nearWide, occupied) {
    const lc = layers.landcover, lu = layers.landuse, tr = layers.transportation;
    const extent = (lc || lu || tr || layers.water || layers.building || { extent: 4096 }).extent;
    const lat = tile2lat(ty + 0.5, TILE_Z);
    const metresPerUnit = 40075016.7 * Math.cos(lat * Math.PI / 180) / Math.pow(2, TILE_Z) / extent;
    const toLL = (x, y) => [tile2lon(tx + x / extent, TILE_Z), tile2lat(ty + y / extent, TILE_Z)];

    const CELL_M = 4, cellU = CELL_M / metresPerUnit;
    const G = Math.ceil(extent / cellU) + 2;
    const blocked = new Uint8Array(G * G);
    const stamp = (x, y, rU) => {
      const r = Math.ceil(rU / cellU);
      const cx = Math.floor(x / cellU), cy = Math.floor(y / cellU);
      for (let i = -r; i <= r; i++) for (let j = -r; j <= r; j++) {
        const gx = cx + i, gy = cy + j;
        if (gx < 0 || gy < 0 || gx >= G || gy >= G || (i * i + j * j) > r * r + 1) continue;
        blocked[gy * G + gx] = 1;
      }
    };
    if (tr) {
      for (const f of tr.features) {
        if (f.type !== 2) continue;
        const clear = ROAD_CLEAR[f.props.class];
        if (!clear || f.props.brunnel === 'tunnel') continue;
        const rU = clear / metresPerUnit;
        for (const line of f.parts) {
          for (let i = 1; i < line.length; i++) {
            const [x0, y0] = line[i - 1], [x1, y1] = line[i];
            const n = Math.max(1, Math.ceil(Math.hypot(x1 - x0, y1 - y0) / (cellU * 0.7)));
            for (let k = 0; k <= n; k++) stamp(x0 + (x1 - x0) * k / n, y0 + (y1 - y0) * k / n, rU);
          }
        }
      }
    }

    const { roads, lights, junctions } = roadsAndLights(tr, extent, metresPerUnit, toLL, near, tx, ty);

    // Rivers and streams: centre lines drawn as wide water bands (and no plants on them).
    const rivers = [];
    if (layers.waterway) {
      for (const f of layers.waterway.features) {
        if (f.type !== 2 || f.props.brunnel === 'tunnel') continue;
        const w = RIVER_W[f.props.class];
        if (!w) continue;
        const rU = w / 2 / metresPerUnit;
        for (const raw of f.parts) {
          for (const run of clipLine(raw, extent)) {
            const ll = run.map(p => toLL(p[0], p[1]));
            if (!ll.some(p => nearWide(p[0], p[1]))) continue;
            rivers.push({ cls: f.props.class, w, coords: ll });
            for (let i = 1; i < run.length; i++) {
              const [x0, y0] = run[i - 1], [x1, y1] = run[i];
              const n = Math.max(1, Math.ceil(Math.hypot(x1 - x0, y1 - y0) / (cellU * 0.7)));
              for (let k = 0; k <= n; k++) stamp(x0 + (x1 - x0) * k / n, y0 + (y1 - y0) * k / n, rU);
            }
          }
        }
      }
    }

    // Water: polygons for the water shader, and blocked for plants.
    const water = [];
    if (layers.water) {
      for (const f of layers.water.features) {
        if (f.type !== 3 || f.props.class === 'swimming_pool') continue;
        const rings = f.parts.map(r => clipRing(r.slice(0, -1), extent)).filter(r => r.length >= 3);
        if (!rings.length) continue;
        fillRings(blocked, G, cellU, rings, 3);
        water.push({ cls: f.props.class || 'lake', rings: rings.map(r => r.map(p => toLL(p[0], p[1]))) });
      }
    }

    // Buildings: footprints (for shadows) and blocked for plants.
    const buildings = [];
    if (layers.building) {
      for (const f of layers.building.features) {
        if (f.type !== 3) continue;
        const rings = f.parts.map(r => clipRing(r.slice(0, -1), extent)).filter(r => r.length >= 3);
        if (!rings.length) continue;
        fillRings(blocked, G, cellU, rings, 2);
        // At z14 buildings of one height arrive merged into one multipolygon:
        // every clockwise (positive-area) ring is a separate footprint.
        for (const ring of rings) {
          let area = 0;
          for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) area += ring[j][0] * ring[i][1] - ring[i][0] * ring[j][1];
          if (area <= 0) continue;
          const [clon, clat] = toLL(ring[0][0], ring[0][1]);
          if (!nearWide(clon, clat)) continue;
          buildings.push({ h: +f.props.render_height || 6, ring: ring.map(p => toLL(p[0], p[1])) });
        }
      }
    }

    const raster = { G, cellU, blocked, extent };
    const plants = [];
    const areas = [];
    for (const [name, layer] of [['landcover', lc], ['landuse', lu]]) {
      if (!layer) continue;
      for (const f of layer.features) {
        if (f.type !== 3) continue;
        const plant = plantingFor(name, f.props);
        if (plant) areas.push([plant, f.parts]);
      }
    }
    // Dense plantings first, so where a park overlaps a wood the wood wins.
    areas.sort((a, b) => a[0].spacing - b[0].spacing);
    for (const [plant, rings] of areas) {
      let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
      for (const r of rings) for (const [x, y] of r) {
        if (x < minX) minX = x; if (y < minY) minY = y; if (x > maxX) maxX = x; if (y > maxY) maxY = y;
      }
      minX = Math.max(minX, 0); minY = Math.max(minY, 0); maxX = Math.min(maxX, extent); maxY = Math.min(maxY, extent);
      const sU = plant.spacing / metresPerUnit;
      const salt = tx * 7919 + ty;
      for (let gy = Math.floor(minY / sU); gy * sU <= maxY; gy++) {
        for (let gx = Math.floor(minX / sU); gx * sU <= maxX; gx++) {
          if (hash(gx, gy, salt) > plant.keep) continue;
          const x = (gx + 0.5 + (hash(gx, gy, salt + 1) - 0.5) * 0.8) * sU;
          const y = (gy + 0.5 + (hash(gx, gy, salt + 2) - 0.5) * 0.8) * sU;
          if (x < 0 || y < 0 || x >= extent || y >= extent) continue;
          const cell = blocked[Math.floor(y / cellU) * G + Math.floor(x / cellU)];
          if (cell || !insideRings(rings, x, y)) continue;
          const [lon, lat2] = toLL(x, y);
          if (!near(lon, lat2) || !occupied.claim(lon, lat2)) continue;
          const u = hash(gx, gy, salt + 3);
          const isBush = plant.kind === 'bush' || hash(gx, gy, salt + 6) < plant.bush * 0.35;
          plants.push(isBush ? bush(lon, lat2, u, hash(gx, gy, salt + 5))
            : tree(lon, lat2, plant.hMin + (plant.hMax - plant.hMin) * u, hash(gx, gy, salt + 4), hash(gx, gy, salt + 5)));
        }
      }
    }
    return { plants, raster, water, buildings, roads, lights, junctions, rivers };
  }

  function tree(lon, lat, h, a, b) { return { kind: 0, lon, lat, h, r: 0.24 + 0.1 * a, k: Math.floor(b * 4) }; }
  function bush(lon, lat, a, b) { return { kind: 1, lon, lat, h: 1.3 + 1.6 * a, r: 1.4 + 1.2 * b, k: Math.floor(b * 4) }; }

  /** Claims ~5 m cells so mapped and satellite plants never stack on one spot. */
  function occupancy(origin) {
    const mLat = 110540, mLon = 111320 * Math.cos(origin[1] * Math.PI / 180);
    const taken = new Set();
    return {
      claim(lon, lat) {
        const cx = Math.floor((lon - origin[0]) * mLon / 5), cy = Math.floor((lat - origin[1]) * mLat / 5);
        for (let i = -1; i <= 1; i++) for (let j = -1; j <= 1; j++) if (taken.has((cx + i) * 1000003 + cy + j)) return false;
        taken.add(cx * 1000003 + cy);
        return true;
      },
    };
  }

  /**
   * Plants where the satellite photo is green and textured like canopy
   * (roadside trees, hedges, scrub the map doesn't record). Flat green fields
   * are mostly left alone: crops are uniform, tree crowns are lumpy.
   */
  async function satelliteGreenery(route, satUrl, near, rasters, occupied, log) {
    const { tiles } = corridor(route, 340, SAT_Z);
    const plants = [];
    const queue = tiles.slice();
    const off = new OffscreenCanvas(256, 256);
    const ctx = off.getContext('2d', { willReadFrequently: true });
    async function worker() {
      while (queue.length) {
        const [x, y] = queue.shift();
        try {
          const res = await fetch(satUrl.replace('{z}', SAT_Z).replace('{x}', x).replace('{y}', y));
          if (!res.ok) continue;
          const bmp = await createImageBitmap(await res.blob());
          ctx.drawImage(bmp, 0, 0, 256, 256);
          const px = ctx.getImageData(0, 0, 256, 256).data;
          scan(px, x, y);
        } catch (e) { log('greenery: tile ' + x + '/' + y + ' failed: ' + e); }
      }
    }
    function scan(px, tx, ty) {
      const at = (i, j) => (Math.min(255, Math.max(0, j)) * 256 + Math.min(255, Math.max(0, i))) * 4;
      const STEP = 3; // ~7 m at z16
      const salt = tx * 31337 + ty;
      for (let j = 1; j < 256; j += STEP) {
        for (let i = 1; i < 256; i += STEP) {
          let r = 0, g = 0, b = 0, g2 = 0;
          for (let dj = -2; dj <= 2; dj++) for (let di = -2; di <= 2; di++) {
            const o = at(i + di, j + dj);
            r += px[o]; g += px[o + 1]; b += px[o + 2]; g2 += px[o + 1] * px[o + 1];
          }
          r /= 25; g /= 25; b /= 25;
          const sd = Math.sqrt(Math.max(0, g2 / 25 - g * g));
          const sum = r + g + b + 1;
          const exg = (2 * g - r - b) / sum;
          const bright = sum / 765;
          let kind = -1;
          if (exg > 0.07 && bright < 0.42 && sd > 7) kind = 0;          // dark, lumpy green: tree crowns
          else if (exg > 0.05 && sd > 5 && bright < 0.55) kind = 1;     // lighter green with texture: bushes
          if (kind < 0) continue;
          const keep = kind === 0 ? 0.92 : 0.45;
          if (hash(i, j, salt) > keep) continue;
          const fx = tx + (i + (hash(i, j, salt + 1) - 0.5) * STEP) / 256;
          const fy = ty + (j + (hash(i, j, salt + 2) - 0.5) * STEP) / 256;
          const lon = tile2lon(fx, SAT_Z), lat = tile2lat(fy, SAT_Z);
          if (!near(lon, lat) || isBlocked(lon, lat)) continue;
          if (!occupied.claim(lon, lat)) continue;
          const u = hash(i, j, salt + 3), v = hash(i, j, salt + 4);
          plants.push(kind === 0 ? tree(lon, lat, 6 + 10 * u, v, hash(i, j, salt + 5)) : bush(lon, lat, u, v));
        }
      }
    }
    const isBlocked = (lon, lat) => blockedAt(rasters, lon, lat);
    await Promise.all([worker(), worker(), worker(), worker(), worker(), worker()]);
    return plants;
  }

  /** True where the 4 m raster says road, building or water. */
  function blockedAt(rasters, lon, lat) {
    const fx = lon2tile(lon, TILE_Z), fy = lat2tile(lat, TILE_Z);
    const rs = rasters.get(Math.floor(fx) + '/' + Math.floor(fy));
    if (!rs) return false;
    const ux = (fx - Math.floor(fx)) * rs.extent, uy = (fy - Math.floor(fy)) * rs.extent;
    return rs.blocked[Math.floor(uy / rs.cellU) * rs.G + Math.floor(ux / rs.cellU)] !== 0;
  }

  function hexagon(lon, lat, radiusM, rot) {
    const mLat = 1 / 110540, mLon = 1 / (111320 * Math.cos(lat * Math.PI / 180));
    const ring = [];
    for (let i = 0; i <= 6; i++) {
      const a = rot + (i % 6) * Math.PI / 3;
      ring.push([lon + Math.cos(a) * radiusM * mLon, lat + Math.sin(a) * radiusM * mLat]);
    }
    return ring;
  }

  /**
   * Plants -> GeoJSON for a fill-extrusion layer. Trees: three tapering,
   * twisted hexagonal tiers (s 0 canopy, 1 crown). Bushes: two low tiers
   * (s 2). Property k picks one of four shades.
   */
  function toGeoJSON(plants) {
    const features = [];
    for (const t of plants) {
      const rot = (t.lon * 1e5 % 1) * Math.PI;
      if (t.kind === 0) {
        const R = t.h * t.r + 1.0;
        [[0.16, 0.5, 0.82], [0.5, 0.8, 1.0], [0.8, 1.0, 0.55]].forEach(([b, h, w], i) => {
          features.push({ type: 'Feature', properties: { b: t.h * b, h: t.h * h, k: t.k, s: i === 2 ? 1 : 0 },
            geometry: { type: 'Polygon', coordinates: [hexagon(t.lon, t.lat, R * w, rot + i * 0.52)] } });
        });
      } else {
        [[0, 0.62, 1.0], [0.62, 1.0, 0.62]].forEach(([b, h, w], i) => {
          features.push({ type: 'Feature', properties: { b: t.h * b, h: t.h * h, k: t.k, s: 2 },
            geometry: { type: 'Polygon', coordinates: [hexagon(t.lon, t.lat, t.r * w, rot + i * 0.52)] } });
        });
      }
    }
    return { type: 'FeatureCollection', features };
  }

  // ---- canopy masses ---------------------------------------------------------------
  //
  // Individual plants are not drawn one by one. Each one adds a soft bump to a
  // density field on a 3 m grid (bigger crowns, bigger bumps); where bumps
  // overlap they merge, so a wood becomes one connected canopy and a line of
  // roadside trees one green band. The field is cut at three levels and each
  // contour becomes an extruded layer (wide low skirt, middle, tall crown
  // tops), which gives lumpy, irregular masses rather than repeated tree
  // models. Roads, buildings and water are carved out of the field first.

  const CANOPY_CELL = 3, CANOPY_CH = 32;
  // Tree tiers: field level, base and top as a share of the local tree height, shade group.
  const TREE_TIERS = [[0.28, 0, 0.62, 0], [0.95, 0.4, 0.86, 1], [1.7, 0.6, 1.0, 1]];
  const BUSH_TIERS = [[0.35, 0, 1.0, 2]];

  function frac(v) { return v - Math.floor(v); }

  function canopy(plants, origin, isBlocked) {
    const C = CANOPY_CELL, CH = CANOPY_CH, N = CH * CH;
    const mLat = 110540, mLon = 111320 * Math.cos(origin[1] * Math.PI / 180);
    const chunks = new Map();
    const ck = (cx, cy) => (cx + 50000) * 100000 + (cy + 50000);
    const chunkAt = (cx, cy) => {
      const key = ck(cx, cy);
      let c = chunks.get(key);
      if (!c || !c.real) {
        c = { cx, cy, real: true, f: [new Float32Array(N), new Float32Array(N)], h: [new Uint8Array(N), new Uint8Array(N)], max: [0, 0] };
        chunks.set(key, c);
      }
      return c;
    };

    // 1. Splat every plant into its field (0 trees, 1 bushes).
    for (const p of plants) {
      const x = (p.lon - origin[0]) * mLon, y = (p.lat - origin[1]) * mLat;
      const tree = p.kind === 0, fi = tree ? 0 : 1;
      const jit = 0.8 + 0.5 * frac(p.lon * 73013.7 + p.lat * 31337.3);
      const rr = (tree ? (p.h * p.r + 1) * 1.35 + 1.6 : p.r * 1.3 + 1.0) * jit;
      const hq = Math.min(255, Math.round(p.h * 4));
      const gx0 = Math.ceil((x - rr) / C), gx1 = Math.floor((x + rr) / C);
      const gy0 = Math.ceil((y - rr) / C), gy1 = Math.floor((y + rr) / C);
      for (let gy = gy0; gy <= gy1; gy++) {
        const dy = gy * C - y;
        for (let gx = gx0; gx <= gx1; gx++) {
          const dx = gx * C - x, q = (dx * dx + dy * dy) / (rr * rr);
          if (q >= 1) continue;
          const v = (1 - q) * (1 - q);
          const c = chunkAt(Math.floor(gx / CH), Math.floor(gy / CH));
          const i = (gy - c.cy * CH) * CH + (gx - c.cx * CH);
          c.f[fi][i] += v;
          if (v > 0.15 && hq > c.h[fi][i]) c.h[fi][i] = hq;
        }
      }
    }

    // 2. Carve out roads, buildings and water; note each chunk's peak.
    for (const c of chunks.values()) {
      for (let i = 0; i < N; i++) {
        if (!c.f[0][i] && !c.f[1][i]) continue;
        const gx = c.cx * CH + (i % CH), gy = c.cy * CH + Math.floor(i / CH);
        if (isBlocked(origin[0] + gx * C / mLon, origin[1] + gy * C / mLat)) { c.f[0][i] = 0; c.f[1][i] = 0; }
      }
      for (let k = 0; k < 2; k++) { let m = 0; for (let i = 0; i < N; i++) if (c.f[k][i] > m) m = c.f[k][i]; c.max[k] = m; }
    }
    // Empty neighbours to the left/below, so every contour square has an owner chunk.
    for (const c of [...chunks.values()]) {
      for (const [dx, dy] of [[-1, 0], [0, -1], [-1, -1]]) {
        const key = ck(c.cx + dx, c.cy + dy);
        if (!chunks.has(key)) chunks.set(key, { cx: c.cx + dx, cy: c.cy + dy, real: false, max: [0, 0] });
      }
    }
    const val = (k, gx, gy) => {
      const c = chunks.get(ck(Math.floor(gx / CH), Math.floor(gy / CH)));
      return c && c.real ? c.f[k][(gy - c.cy * CH) * CH + (gx - c.cx * CH)] : 0;
    };
    const height = (k, gx, gy) => {
      const c = chunks.get(ck(Math.floor(gx / CH), Math.floor(gy / CH)));
      return c && c.real ? c.h[k][(gy - c.cy * CH) * CH + (gx - c.cx * CH)] / 4 : 0;
    };

    // 3. Marching squares at one level -> closed rings in local metres
    //    (counter-clockwise around filled areas, clockwise around clearings).
    function contour(k, thr) {
      const next = new Map(), pos = new Map();
      const ek = (gx, gy, v) => ((gx + 50000) * 100000 + (gy + 50000)) * 2 + v;
      function square(gx, gy, a, b, cc, d) {
        const idx = (a >= thr ? 1 : 0) | (b >= thr ? 2 : 0) | (cc >= thr ? 4 : 0) | (d >= thr ? 8 : 0);
        if (idx === 0 || idx === 15) return;
        const E = {
          B: () => [ek(gx, gy, 0), (gx + (thr - a) / (b - a)) * C, gy * C],
          R: () => [ek(gx + 1, gy, 1), (gx + 1) * C, (gy + (thr - b) / (cc - b)) * C],
          T: () => [ek(gx, gy + 1, 0), (gx + (thr - d) / (cc - d)) * C, (gy + 1) * C],
          L: () => [ek(gx, gy, 1), gx * C, (gy + (thr - a) / (d - a)) * C],
        };
        const seg = (f, t) => { const p = E[f](), q = E[t](); next.set(p[0], q[0]); pos.set(p[0], [p[1], p[2]]); };
        switch (idx) {
          case 1: seg('B', 'L'); break; case 2: seg('R', 'B'); break; case 4: seg('T', 'R'); break; case 8: seg('L', 'T'); break;
          case 3: seg('R', 'L'); break; case 6: seg('T', 'B'); break; case 12: seg('L', 'R'); break; case 9: seg('B', 'T'); break;
          case 14: seg('L', 'B'); break; case 13: seg('B', 'R'); break; case 11: seg('R', 'T'); break; case 7: seg('T', 'L'); break;
          case 5: if ((a + b + cc + d) / 4 >= thr) { seg('B', 'R'); seg('T', 'L'); } else { seg('B', 'L'); seg('T', 'R'); } break;
          case 10: if ((a + b + cc + d) / 4 >= thr) { seg('L', 'B'); seg('R', 'T'); } else { seg('R', 'B'); seg('L', 'T'); } break;
        }
      }
      for (const c of chunks.values()) {
        const full = c.real && c.max[k] >= thr;
        const f = c.real ? c.f[k] : null;
        for (let ly = 0; ly < CH; ly++) {
          for (let lx = 0; lx < CH; lx++) {
            const edge = lx === CH - 1 || ly === CH - 1;
            if (!full && !edge) continue;
            const gx = c.cx * CH + lx, gy = c.cy * CH + ly;
            if (!edge) {
              const i = ly * CH + lx;
              square(gx, gy, f[i], f[i + 1], f[i + CH + 1], f[i + CH]);
            } else {
              square(gx, gy, val(k, gx, gy), val(k, gx + 1, gy), val(k, gx + 1, gy + 1), val(k, gx, gy + 1));
            }
          }
        }
      }
      const rings = [];
      for (const start of next.keys()) {
        const ring = [];
        let key = start;
        while (key !== undefined && next.has(key)) {
          ring.push(pos.get(key));
          const nk = next.get(key);
          next.delete(key);
          key = nk;
        }
        if (ring.length >= 4) rings.push(ring);
      }
      return rings;
    }

    const area = r => { let s = 0; for (let i = 0, j = r.length - 1; i < r.length; j = i++) s += r[j][0] * r[i][1] - r[i][0] * r[j][1]; return s / 2; };
    const inside = (r, x, y) => {
      let ins = false;
      for (let i = 0, j = r.length - 1; i < r.length; j = i++) {
        const xi = r[i][0], yi = r[i][1], xj = r[j][0], yj = r[j][1];
        if ((yi > y) !== (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) ins = !ins;
      }
      return ins;
    };
    function simplify(r, tol) {   // Douglas-Peucker on a closed ring
      if (r.length < 8) return r;
      const keep = new Uint8Array(r.length);
      const stack = [[0, r.length - 1]];
      keep[0] = keep[r.length - 1] = 1;
      while (stack.length) {
        const [a, b] = stack.pop();
        const [ax, ay] = r[a], [bx, by] = r[b];
        const dx = bx - ax, dy = by - ay, L = Math.hypot(dx, dy) || 1e-9;
        let best = -1, bd = tol;
        for (let i = a + 1; i < b; i++) {
          const d = Math.abs((r[i][0] - ax) * dy - (r[i][1] - ay) * dx) / L;
          if (d > bd) { bd = d; best = i; }
        }
        if (best > 0) { keep[best] = 1; stack.push([a, best], [best, b]); }
      }
      const out = r.filter((_, i) => keep[i]);
      return out.length >= 4 ? out : r;
    }
    function chaikin(r) {        // one corner-cutting pass: rounded, organic outlines
      if (r.length < 4) return r;
      const out = [];
      for (let i = 0; i < r.length; i++) {
        const p = r[i], q = r[(i + 1) % r.length];
        out.push([0.75 * p[0] + 0.25 * q[0], 0.75 * p[1] + 0.25 * q[1]], [0.25 * p[0] + 0.75 * q[0], 0.25 * p[1] + 0.75 * q[1]]);
      }
      return out;
    }
    const toLL = p => [origin[0] + p[0] / mLon, origin[1] + p[1] / mLat];
    const ringHeight = (k, r) => {
      let s = 0, n = 0;
      for (let i = 0; i < r.length; i += 2) {
        const gx = Math.round(r[i][0] / C), gy = Math.round(r[i][1] / C);
        let m = 0;
        for (let a = -1; a <= 1; a++) for (let b = -1; b <= 1; b++) m = Math.max(m, height(k, gx + a, gy + b));
        if (m > 0) { s += m; n++; }
      }
      return n ? s / n : (k === 0 ? 9 : 2);
    };

    const features = [];
    let masses = 0;
    for (const [k, tiers] of [[0, TREE_TIERS], [1, BUSH_TIERS]]) {
      tiers.forEach(([thr, b, top, group], tier) => {
        const outers = [], holes = [];
        for (const raw of contour(k, thr)) {
          const r = chaikin(simplify(raw, 1.0));
          const a = area(r);
          if (Math.abs(a) < (tier ? 4 : 8)) continue;
          let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
          for (const [x, y] of r) { if (x < x0) x0 = x; if (y < y0) y0 = y; if (x > x1) x1 = x; if (y > y1) y1 = y; }
          (a > 0 ? outers : holes).push({ r, a: Math.abs(a), box: [x0, y0, x1, y1], holes: [] });
        }
        // Each clearing goes into the smallest filled ring around it.
        for (const h of holes) {
          const [px, py] = h.r[0];
          let best = null;
          for (const o of outers) {
            if (px < o.box[0] || px > o.box[2] || py < o.box[1] || py > o.box[3]) continue;
            if ((!best || o.a < best.a) && o.a > h.a && inside(o.r, px, py)) best = o;
          }
          if (best) best.holes.push(h.r);
        }
        for (const o of outers) {
          const H = ringHeight(k, o.r);
          const seed = frac(o.r[0][0] * 0.1371 + o.r[0][1] * 0.2113);
          const vary = 0.88 + 0.24 * seed;
          const close = r => { const ll = r.map(toLL); ll.push(ll[0]); return ll; };
          features.push({ type: 'Feature',
            properties: { b: +(H * b).toFixed(1), h: +(H * top * vary).toFixed(1), s: group, k: Math.floor(frac(seed * 7.31) * 4) },
            geometry: { type: 'Polygon', coordinates: [close(o.r)].concat(o.holes.map(close)) } });
          if (tier === 0) masses++;
        }
      });
    }
    return { geojson: { type: 'FeatureCollection', features }, masses };
  }

  /** An even, deterministic subset of at most cap items. */
  function thinTo(list, cap) {
    if (list.length <= cap) return list;
    const step = list.length / cap;
    return Array.from({ length: cap }, (_, i) => list[Math.floor(i * step)]);
  }

  /**
   * Reads the map around the route once and returns everything the scene
   * grows from it: plants (GeoJSON), water polygons and building footprints.
   * tileUrl is the vector source template; satUrl the imagery template
   * ({z}/{y}/{x} order as Esri uses) or null to skip the satellite pass.
   */
  async function grow(route, tileUrl, opts) {
    const radius = (opts && opts.radius) || 320;
    const log = (opts && opts.log) || (() => {});
    const { tiles, near } = corridor(route, radius, TILE_Z);
    const wide = corridor(route, 700, TILE_Z);
    const occupied = occupancy(route[0]);
    const mapped = [], water = [], buildings = [], roads = [], lights = [], junctions = [], rivers = [];
    const rasters = new Map();
    const queue = tiles.slice();
    let done = 0;
    async function worker() {
      while (queue.length) {
        const [x, y] = queue.shift();
        try {
          const url = tileUrl.replace('{z}', TILE_Z).replace('{x}', x).replace('{y}', y);
          const res = await fetch(url);
          if (!res.ok) continue;
          const bytes = new Uint8Array(await res.arrayBuffer());
          const layers = decodeTile(bytes, ['landcover', 'landuse', 'transportation', 'water', 'waterway', 'building']);
          const out = processTile(layers, x, y, near, wide.near, occupied);
          rasters.set(x + '/' + y, out.raster);
          for (const p of out.plants) mapped.push(p);
          for (const w of out.water) water.push(w);
          for (const b of out.buildings) buildings.push(b);
          for (const r of out.roads) roads.push(r);
          for (const l of out.lights) lights.push(l);
          for (const j of out.junctions) junctions.push(j);
          for (const r of out.rivers) rivers.push(r);
        } catch (e) { log('map tile ' + x + '/' + y + ' failed: ' + e); }
        done++;
      }
    }
    await Promise.all([worker(), worker(), worker(), worker()]);
    // Workers finish in network order; sort so the result never depends on it.
    const byPos = (a, b) => a.lon - b.lon || a.lat - b.lat;
    mapped.sort(byPos);
    let sat = [];
    if (opts && opts.satUrl) {
      sat = await satelliteGreenery(route, opts.satUrl, near, rasters, occupancyFrom(mapped, route[0]), log);
      sat.sort(byPos);
    }
    const all = mapped.concat(sat);
    const trees = thinTo(all.filter(p => p.kind === 0), (opts && opts.treeCap) || 60000);
    const bushes = thinTo(all.filter(p => p.kind === 1), (opts && opts.bushCap) || 40000);
    const mass = canopy(trees.concat(bushes), route[0], (lon, lat) => blockedAt(rasters, lon, lat));
    const byXY = (a, b) => a.coords[0][0] - b.coords[0][0] || a.coords[0][1] - b.coords[0][1];
    return {
      geojson: mass.geojson, masses: mass.masses,
      trees: trees.length, bushes: bushes.length, fromMap: mapped.length, fromSatellite: sat.length,
      water, buildings, tiles: done,
      rivers: rivers.sort(byXY),
      junctions: junctions.sort((a, b) => a.lon - b.lon || a.lat - b.lat),
      roads: roads.sort((a, b) => a.coords[0][0] - b.coords[0][0] || a.coords[0][1] - b.coords[0][1]),
      lights: thinTo(lights.sort(byPos), (opts && opts.lightCap) || 3000),
    };
  }

  /** Occupancy pre-filled with the mapped plants (so it's independent of fetch order). */
  function occupancyFrom(plants, origin) {
    const occ = occupancy(origin);
    for (const p of plants) occ.claim(p.lon, p.lat);
    return occ;
  }

  root.Vegetation = { grow, canopy, decodeTile, processTile, corridor, clipRing, lon2tile, lat2tile, TILE_Z };
})(typeof window !== 'undefined' ? window : globalThis);
