package com.tvsdash.app.analytics

import java.io.File

/**
 * Congestion detection with NO fixed speed cut-off.
 *
 * "Slow" only means something relative to where you are: 20 km/h is free-flow
 * in an old-city lane and a jam on a ring road. So every point is judged
 * against a local free-flow reference:
 *
 *  1. Learned per location: the 85th-percentile moving speed the rider has
 *     recorded in that ~200 m cell across ALL past rides ([SpeedBaseline]) -
 *     once a cell has enough samples.
 *  2. Otherwise, from this ride itself: the 85th-percentile speed in a
 *     +/-2 min window around the point (how fast the road lets you go nearby).
 *
 * A point is congested when speed < [SLOW_FRACTION] of that reference AND the
 * engine is loafing (RPM below [LOW_RPM_FRACTION] of redline, i.e. idling /
 * clutch-crawling, not climbing or launching hard). A run of those lasting
 * [MIN_MS] or more is a congestion range: CRAWL while still moving, SIGNAL when
 * stopped with the engine running. Engine-off stops are never traffic.
 */
object AdaptiveCongestion {

    private const val SLOW_FRACTION = 0.40f
    private const val LOW_RPM_FRACTION = 0.40f
    private const val MIN_MS = 15_000L
    private const val STOP_KMH = 3f
    private const val WINDOW_MS = 120_000L
    private const val REF_MIN_KMH = 18f
    private const val REF_MAX_KMH = 90f
    private const val SIGNAL_MAX_UNKNOWN_MS = 3 * 60_000L

    fun ranges(
        times: LongArray,
        speedsKmh: FloatArray,
        engineOn: Array<Boolean?>? = null,
        lats: DoubleArray? = null,
        lons: DoubleArray? = null,
        rpm: FloatArray? = null,
        redlineRpm: Int = 10_000,
        baseline: SpeedBaseline.Model? = null,
    ): List<RideEventDetector.TrafficRange> {
        val n = speedsKmh.size
        if (n < 3) return emptyList()
        val ref = localReference(times, speedsKmh)
        val lowRpm = redlineRpm * LOW_RPM_FRACTION
        val congested = BooleanArray(n) { i ->
            val learned = if (lats != null && lons != null) baseline?.freeFlowKmh(lats[i], lons[i]) else null
            val freeFlow = (learned ?: ref[i]).coerceIn(REF_MIN_KMH, REF_MAX_KMH)
            val slow = speedsKmh[i] < freeFlow * SLOW_FRACTION
            val loafing = rpm == null || rpm[i] < lowRpm
            slow && loafing && engineOn?.get(i) != false
        }
        val out = ArrayList<RideEventDetector.TrafficRange>()
        var s = -1
        fun close(endEx: Int) {
            val st = s; s = -1
            if (st < 0) return
            val e = endEx - 1
            val dur = times[e] - times[st]
            if (dur < MIN_MS) return
            var sum = 0f
            for (i in st..e) sum += speedsKmh[i]
            val stopped = sum / (e - st + 1) < STOP_KMH
            val engineKnownOn = rpm != null || (engineOn?.let { a -> (st..e).count { a[it] == true } * 2 >= (e - st + 1) } ?: false)
            when {
                !stopped -> out += RideEventDetector.TrafficRange(st..e, RideEventDetector.TrafficKind.CRAWL)
                engineKnownOn || dur <= SIGNAL_MAX_UNKNOWN_MS -> out += RideEventDetector.TrafficRange(st..e, RideEventDetector.TrafficKind.SIGNAL)
            }
        }
        for (i in 0 until n) {
            if (congested[i]) { if (s < 0) s = i } else if (s >= 0) close(i)
        }
        if (s >= 0) close(n)
        return out
    }

    /** 85th-percentile moving speed within +/- [WINDOW_MS] of each point (two-pointer sweep). */
    private fun localReference(times: LongArray, v: FloatArray): FloatArray {
        val n = v.size
        val out = FloatArray(n)
        var lo = 0; var hi = 0
        val buf = ArrayList<Float>()
        for (i in 0 until n) {
            while (lo < n && times[lo] < times[i] - WINDOW_MS) lo++
            while (hi < n && times[hi] <= times[i] + WINDOW_MS) hi++
            buf.clear()
            for (k in lo until hi) if (v[k] > STOP_KMH) buf += v[k]
            out[i] = if (buf.size < 5) REF_MIN_KMH else { buf.sort(); buf[(buf.size * 0.85f).toInt().coerceAtMost(buf.size - 1)] }
        }
        return out
    }
}

/**
 * Per-location free-flow speeds learned from every recorded ride: the
 * 85th-percentile moving speed per ~200 m cell. Cached in memory and rebuilt
 * when the set of ride files changes.
 */
object SpeedBaseline {
    private const val MIN_SAMPLES = 25

    class Model internal constructor(private val cells: Map<TrafficPredictor.CellKey, Float>) {
        fun freeFlowKmh(lat: Double, lon: Double): Float? = cells[TrafficPredictor.cellKeyOf(lat, lon)]
        val size get() = cells.size
    }

    @Volatile private var cached: Pair<String, Model>? = null

    fun get(files: List<File>): Model {
        val sig = files.joinToString("|") { "${it.name}:${it.length()}" }
        cached?.let { if (it.first == sig) return it.second }
        val acc = HashMap<TrafficPredictor.CellKey, ArrayList<Float>>()
        for (f in files) {
            for (p in GpxParser.parse(f)) {
                val v = p.speedKmh ?: continue
                if (v < 3f) continue
                acc.getOrPut(TrafficPredictor.cellKeyOf(p.lat, p.lon)) { ArrayList() } += v
            }
        }
        val model = Model(acc.filterValues { it.size >= MIN_SAMPLES }.mapValues { (_, l) ->
            l.sort(); l[(l.size * 0.85f).toInt().coerceAtMost(l.size - 1)]
        })
        cached = sig to model
        return model
    }
}
