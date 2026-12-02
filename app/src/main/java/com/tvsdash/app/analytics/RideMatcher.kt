package com.tvsdash.app.analytics

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns a recorded ride into the road-aligned path the cinematic 3D replay
 * draws (PROTOTYPE).
 *
 * Raw phone GPS wanders 5-20 m off the road, cuts corners and drifts while
 * stopped, which looks wrong the moment it's drawn on 3D buildings. Map
 * matching asks a router which roads the track most likely followed and
 * returns that road geometry. Speed and time come from the recording; each
 * kept GPS sample is placed at its distance along the matched road, so the
 * speed heatmap lines up with the road it was ridden on.
 *
 * Matching uses the public Valhalla server run by FOSSGIS
 * (valhalla1.openstreetmap.de, OpenStreetMap data): no key, a whole ride per
 * request, fair use about one request a second. Fine for trying this out,
 * not for every rider of a public release.
 * PRIVACY: snapping sends a thinned copy of the track to that server, which
 * the app's "nothing leaves your phone" promise does not cover yet.
 *
 * Learned on the emulator with real roads (see RideMatcherTest):
 * - The OSRM demo server caps map matching at 10 points per request, which
 *   means 100+ requests per hour of riding. Valhalla takes the whole ride.
 * - Points must be spaced by DISTANCE: stationary jitter (a signal stop, a
 *   slow pull-away) looks like riding backwards and stops the match dead.
 * - The router's own rules must be off (access, one-ways, turn restrictions):
 *   the ride happened, and park roads or a summit road otherwise end it early.
 * - Hairpins can still break a match. The loop below resumes from the input
 *   point nearest where the match stopped, bridging the gap with raw points.
 */
object RideMatcher {

    data class Pt(val lat: Double, val lon: Double)

    /** One kept GPS sample, placed on the path. */
    data class Sample(val distM: Double, val speedKmh: Float, val timeMs: Long)

    class Path(
        val line: List<Pt>,
        val cumDistM: DoubleArray,
        val samples: List<Sample>,
        /** True when [line] is road-snapped; false when it's the cleaned raw track. */
        val snapped: Boolean,
        val note: String,
    ) {
        val totalM: Double get() = if (cumDistM.isEmpty()) 0.0 else cumDistM.last()
    }

    private const val VALHALLA = "https://valhalla1.openstreetmap.de/trace_route"
    private const val MATCH_SPACING_M = 20.0
    private const val RESUME_RADIUS_M = 40.0
    private const val MAX_REQUESTS = 40
    private const val MIN_SPACING_M = 20.0
    private const val MAX_GAP_MS = 10_000L
    private const val LATER_SEGMENT_MARGIN_M = 3.0
    private const val BACK_TOLERANCE_M = 40.0
    private const val MAX_SPEED_MPS = 60.0
    private const val MIN_AHEAD_M = 150.0

    /**
     * Builds the path, from [cacheDir] when this exact ride was matched before.
     * Network and slow: call off the main thread. [progress] gets status text.
     */
    fun build(
        series: RideSeriesBuilder.RideSeries,
        rideFile: File,
        cacheDir: File,
        snap: Boolean,
        progress: (String) -> Unit = {},
    ): Path {
        val n = series.points.size
        val lats = DoubleArray(n) { series.points[it].lat }
        val lons = DoubleArray(n) { series.points[it].lon }
        val keep = thin(lats, lons, series.timesMs)
        val kept = keep.map { Pt(lats[it], lons[it]) }

        if (snap) {
            // Keyed on the content, not the timestamp: re-importing a ride rewrites the file.
            val crc = java.util.zip.CRC32().apply { runCatching { update(rideFile.readBytes()) } }.value
            val cache = File(cacheDir, "${rideFile.name}.${rideFile.length()}.$crc.matched")
            val cached = readCache(cache)
            val result = cached?.let { Match(it, rawShare = 0.0) }
                ?: runCatching { matchAll(spaced(lats, lons, MATCH_SPACING_M), progress) }
                    .onFailure { com.tvsdash.app.logging.AppLogger.log("Cinematic", "!! matching failed: $it") }
                    .getOrNull()
                    ?.also { if (it.rawShare < 0.5) writeCache(cache, it.line) }
            if (result != null && result.rawShare < 0.5) {
                val note = if (result.rawShare <= 0.05) "Snapped to roads" else "Partly snapped to roads"
                return assemble(result.line, kept, keep, series, snapped = true, note = note)
            }
        }
        // Fallback: the cleaned raw track (light smoothing takes the zig-zag out).
        val smooth = smooth(kept)
        return assemble(
            smooth, kept, keep, series, snapped = false,
            note = if (snap) "Couldn't snap to roads (offline?), so this is raw GPS" else "Raw GPS",
        )
    }

    /** Points at least [spacingM] apart, plus the last: what the matcher gets. */
    fun spaced(lats: DoubleArray, lons: DoubleArray, spacingM: Double): List<Pt> {
        if (lats.isEmpty()) return emptyList()
        val out = arrayListOf(Pt(lats[0], lons[0]))
        for (i in 1 until lats.size) {
            val last = out.last()
            if (meters(last.lat, last.lon, lats[i], lons[i]) >= spacingM) out.add(Pt(lats[i], lons[i]))
        }
        val end = Pt(lats.last(), lons.last())
        if (out.last() != end) out.add(end)
        return out
    }

    /** Indices to keep: one every [MIN_SPACING_M] metres or [MAX_GAP_MS], plus first and last. */
    fun thin(lats: DoubleArray, lons: DoubleArray, timesMs: LongArray): List<Int> {
        if (lats.isEmpty()) return emptyList()
        val out = arrayListOf(0)
        for (i in 1 until lats.size - 1) {
            val j = out.last()
            if (meters(lats[j], lons[j], lats[i], lons[i]) >= MIN_SPACING_M || timesMs[i] - timesMs[j] >= MAX_GAP_MS) out.add(i)
        }
        if (lats.size > 1) out.add(lats.size - 1)
        return out
    }

    private fun assemble(
        line: List<Pt>,
        kept: List<Pt>,
        keep: List<Int>,
        series: RideSeriesBuilder.RideSeries,
        snapped: Boolean,
        note: String,
    ): Path {
        val cum = cumulative(line)
        val dists = projectMonotonic(line, cum, kept, keep.map { series.timesMs[it] })
        val samples = keep.indices.map { k -> Sample(dists[k], series.speedKmh[keep[k]], series.timesMs[keep[k]]) }
        return Path(line, cum, samples, snapped, note)
    }

    // ---- Valhalla ---------------------------------------------------------

    class Match(val line: List<Pt>, /** Share of input points bridged raw (0 = all snapped). */ val rawShare: Double)

    /**
     * Matches [pts] in as few requests as possible. When a match stops short
     * (hairpins, a gap), it resumes from the input point nearest the matched
     * end, bridging two raw points across the trouble spot.
     */
    private fun matchAll(pts: List<Pt>, progress: (String) -> Unit): Match? {
        if (pts.size < 2) return null
        val out = ArrayList<Pt>()
        var start = 0
        var raw = 0
        var requests = 0
        while (start < pts.size - 1 && requests < MAX_REQUESTS) {
            if (requests > 0) Thread.sleep(1100) // fair use: about one request a second
            requests++
            progress("Snapping to roads… ${(100 * start / pts.size)}%")
            val sub = pts.subList(start, pts.size)
            val shape = runCatching { request(sub) }.getOrNull()
            if (shape == null || shape.size < 2) {
                // Nothing matched from here: keep a few raw points and try past them.
                val next = minOf(pts.size - 1, start + 5)
                appendDistinct(out, pts.subList(start, next + 1))
                raw += next - start
                start = next
                continue
            }
            appendDistinct(out, shape)
            val reach = furthestNear(sub, shape.last(), RESUME_RADIUS_M)
            if (start + reach >= pts.size - 2) break
            val next = minOf(pts.size - 1, start + reach + 2)
            appendDistinct(out, pts.subList(start + reach, next + 1))
            raw += next - (start + reach)
            start = next
        }
        if (out.size < 2) return null
        return Match(out, raw.toDouble() / pts.size)
    }

    /** Index of the last point in [pts] within [radiusM] of [end] (0 if none). */
    fun furthestNear(pts: List<Pt>, end: Pt, radiusM: Double): Int {
        for (i in pts.indices.reversed()) {
            if (meters(pts[i].lat, pts[i].lon, end.lat, end.lon) < radiusM) return i
        }
        return 0
    }

    private fun appendDistinct(out: MutableList<Pt>, pts: List<Pt>) {
        for (p in pts) {
            val last = out.lastOrNull()
            if (last == null || meters(last.lat, last.lon, p.lat, p.lon) > 0.5) out.add(p)
        }
    }

    private fun request(pts: List<Pt>): List<Pt>? {
        val body = org.json.JSONObject().apply {
            put("shape", org.json.JSONArray().apply {
                pts.forEach { put(org.json.JSONObject().put("lat", it.lat).put("lon", it.lon)) }
            })
            put("costing", "motorcycle")
            put("shape_match", "map_snap")
            put("costing_options", org.json.JSONObject().put("motorcycle", org.json.JSONObject()
                .put("ignore_access", true).put("ignore_restrictions", true)
                .put("ignore_oneways", true).put("ignore_closures", true)))
            put("trace_options", org.json.JSONObject().put("search_radius", 30).put("gps_accuracy", 15))
        }.toString()
        val conn = (URL(VALHALLA).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 45_000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "NavigatorTVS")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) return null
            parseTrace(conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
    }

    /** The matched road shape from a trace_route response: every leg, in order. */
    fun parseTrace(json: String): List<Pt>? {
        val trip = org.json.JSONObject(json).optJSONObject("trip") ?: return null
        val legs = trip.optJSONArray("legs") ?: return null
        val out = ArrayList<Pt>()
        for (i in 0 until legs.length()) {
            appendDistinct(out, decodePolyline6(legs.getJSONObject(i).optString("shape")))
        }
        return out.takeIf { it.size >= 2 }
    }

    /** Google's encoded-polyline format at 6 decimal places, as Valhalla returns it. */
    fun decodePolyline6(encoded: String): List<Pt> {
        val out = ArrayList<Pt>()
        var index = 0
        var lat = 0L
        var lon = 0L
        while (index < encoded.length) {
            for (which in 0..1) {
                var shift = 0
                var result = 0L
                while (true) {
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1f).toLong() shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                val delta = if (result and 1L != 0L) (result shr 1).inv() else result shr 1
                if (which == 0) lat += delta else lon += delta
            }
            out.add(Pt(lat / 1e6, lon / 1e6))
        }
        return out
    }

    // ---- geometry ---------------------------------------------------------

    fun cumulative(line: List<Pt>): DoubleArray {
        val d = DoubleArray(line.size)
        for (i in 1 until line.size) d[i] = d[i - 1] + meters(line[i - 1].lat, line[i - 1].lon, line[i].lat, line[i].lon)
        return d
    }

    /**
     * Distance along [line] for each of [pts], in ride order.
     *
     * Each point may only land near where the previous one did: no more than
     * [BACK_TOLERANCE_M] behind it (GPS drift while stopped is often 20-40 m;
     * after a real U-turn the replay holds that long before switching legs,
     * which reads fine in a film), and no further ahead than the
     * time since the previous point allows at [MAX_SPEED_MPS]. That is what
     * keeps an out-and-back honest - both legs lie on the same road and fit a
     * point equally well, so without these bounds the replay jumps between
     * them. Within the bounds, the earliest stretch wins unless a later one is
     * clearly closer.
     *
     * [timesMs], when given, enables the "how far ahead" bound; without it any
     * forward jump is allowed.
     */
    fun projectMonotonic(line: List<Pt>, cum: DoubleArray, pts: List<Pt>, timesMs: List<Long>? = null): DoubleArray {
        val out = DoubleArray(pts.size)
        if (line.size < 2) return out
        var seg = 0
        var lastD = 0.0
        for ((k, p) in pts.withIndex()) {
            val maxAhead = if (timesMs != null && k > 0) {
                maxOf(MIN_AHEAD_M, (timesMs[k] - timesMs[k - 1]) / 1000.0 * MAX_SPEED_MPS)
            } else Double.MAX_VALUE
            var bestD = Double.NaN
            var bestErr = Double.MAX_VALUE
            var bestSeg = seg
            // Start a little behind the last segment so jitter can settle back onto it.
            var s = seg
            while (s > 0 && cum[seg] - cum[s] < BACK_TOLERANCE_M) s--
            val stop = line.size - 1
            while (s < stop) {
                if (cum[s] > lastD + maxAhead) break
                val (along, err) = projectOnSegment(line[s], line[s + 1], p)
                val d = cum[s] + along
                val inRange = d >= lastD - BACK_TOLERANCE_M && d <= lastD + maxAhead
                if (inRange && (bestD.isNaN() || err + LATER_SEGMENT_MARGIN_M < bestErr)) {
                    bestErr = err
                    bestSeg = s
                    bestD = d
                }
                s++
            }
            if (!bestD.isNaN()) {
                lastD = maxOf(lastD, bestD)
                seg = bestSeg
            }
            out[k] = lastD
        }
        return out
    }

    /** (metres along a->b to the foot of p, metres from p to that foot), in a local flat frame. */
    private fun projectOnSegment(a: Pt, b: Pt, p: Pt): Pair<Double, Double> {
        val kx = 111_320.0 * cos(Math.toRadians(a.lat))
        val ky = 110_540.0
        val bx = (b.lon - a.lon) * kx; val by = (b.lat - a.lat) * ky
        val px = (p.lon - a.lon) * kx; val py = (p.lat - a.lat) * ky
        val len2 = bx * bx + by * by
        if (len2 == 0.0) return 0.0 to sqrt(px * px + py * py)
        val t = ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        val fx = bx * t; val fy = by * t
        return sqrt(len2) * t to sqrt((px - fx) * (px - fx) + (py - fy) * (py - fy))
    }

    private fun smooth(pts: List<Pt>): List<Pt> {
        if (pts.size < 3) return pts
        return pts.indices.map { i ->
            if (i == 0 || i == pts.size - 1) pts[i]
            else Pt((pts[i - 1].lat + pts[i].lat * 2 + pts[i + 1].lat) / 4, (pts[i - 1].lon + pts[i].lon * 2 + pts[i + 1].lon) / 4)
        }
    }

    fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    // ---- cache: one "lat,lon" per line -----------------------------------

    private fun readCache(f: File): List<Pt>? = runCatching {
        f.readLines().mapNotNull { l ->
            val (a, b) = l.split(',').takeIf { it.size == 2 } ?: return@mapNotNull null
            Pt(a.toDouble(), b.toDouble())
        }.takeIf { it.size >= 2 }
    }.getOrNull()

    private fun writeCache(f: File, line: List<Pt>) {
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(line.joinToString("\n") { "%.6f,%.6f".format(java.util.Locale.US, it.lat, it.lon) })
        }
    }

    // ---- hand-off to the 3D page -----------------------------------------

    /** The JSON the cinematic page reads: lon/lat line, cumulative metres, samples. */
    fun toJson(path: Path, title: String): String {
        val sb = StringBuilder(path.line.size * 40 + path.samples.size * 32)
        sb.append("{\"title\":").append(quote(title))
        sb.append(",\"snapped\":").append(path.snapped)
        sb.append(",\"note\":").append(quote(path.note))
        sb.append(",\"line\":[")
        path.line.forEachIndexed { i, p ->
            if (i > 0) sb.append(',')
            sb.append('[').append("%.6f".format(java.util.Locale.US, p.lon)).append(',')
                .append("%.6f".format(java.util.Locale.US, p.lat)).append(']')
        }
        sb.append("],\"d\":[")
        path.cumDistM.forEachIndexed { i, d -> if (i > 0) sb.append(','); sb.append("%.1f".format(java.util.Locale.US, d)) }
        sb.append("],\"samples\":[")
        path.samples.forEachIndexed { i, s ->
            if (i > 0) sb.append(',')
            sb.append('[').append("%.1f".format(java.util.Locale.US, s.distM)).append(',')
                .append("%.1f".format(java.util.Locale.US, s.speedKmh)).append(',').append(s.timeMs).append(']')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun quote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""
}
