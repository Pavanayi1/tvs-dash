package com.tvsdash.app.analytics

/**
 * Efficient-riding analysis from the bike's own RPM (TVS cluster telemetry,
 * recorded per GPS point as od:rpm).
 *
 * "High rev" = RPM above [thresholdFraction] (default 70%) of the rider's
 * redline. Consecutive high-rev points within [MERGE_MS] collapse into one
 * event so a single long pull shows as one map marker, not fifty.
 */
object RevAnalyzer {

    private const val MERGE_MS = 8_000L
    private const val MIN_EVENT_MS = 1_500L

    data class RevEvent(val pointIndex: Int, val startMs: Long, val durationMs: Long, val peakRpm: Int, val gear: Int?)

    data class Result(
        /** Per-point RPM with gaps carried forward; null when the ride has no RPM at all. */
        val rpm: FloatArray?,
        val events: List<RevEvent>,
        val thresholdRpm: Int,
        /** Share of engine-on time spent above the threshold, 0..1. */
        val highRevShare: Float,
        val avgRpm: Int,
        val maxRpm: Int,
        /** 0..100: penalises time over the line, number of rev events, and lugging/over-revving in low gears. */
        val efficiencyScore: Int,
    )

    fun analyze(
        points: List<GpxParser.TrackPoint>,
        timesMs: LongArray,
        redlineRpm: Int,
        thresholdFraction: Float = 0.70f,
        distanceKm: Double,
    ): Result {
        val threshold = (redlineRpm * thresholdFraction).toInt()
        if (points.none { it.rpm != null }) return Result(null, emptyList(), threshold, 0f, 0, 0, 100)
        val n = points.size
        val rpm = FloatArray(n)
        var last = points.firstNotNullOfOrNull { it.rpm }?.toFloat() ?: 0f
        for (i in 0 until n) { points[i].rpm?.let { last = it.toFloat() }; rpm[i] = last }

        var onMs = 0L; var highMs = 0L; var sum = 0.0; var cnt = 0; var max = 0
        for (i in 1 until n) {
            val dt = (timesMs[i] - timesMs[i - 1]).coerceIn(0L, 10_000L)
            if (rpm[i] > 300) { onMs += dt; sum += rpm[i]; cnt++ }
            if (rpm[i] > threshold) highMs += dt
            if (rpm[i] > max) max = rpm[i].toInt()
        }

        val events = ArrayList<RevEvent>()
        var start = -1; var peak = 0; var peakIdx = 0; var lastHighMs = 0L
        fun close(endMs: Long) {
            if (start < 0) return
            val dur = endMs - timesMs[start]
            if (dur >= MIN_EVENT_MS) events += RevEvent(peakIdx, timesMs[start], dur, peak, points[peakIdx].gear)
            start = -1; peak = 0
        }
        for (i in 0 until n) {
            if (rpm[i] > threshold) {
                if (start >= 0 && timesMs[i] - lastHighMs > MERGE_MS) close(lastHighMs)
                if (start < 0) start = i
                if (rpm[i] > peak) { peak = rpm[i].toInt(); peakIdx = i }
                lastHighMs = timesMs[i]
            }
        }
        close(lastHighMs)

        val share = if (onMs > 0) highMs.toFloat() / onMs else 0f
        val perKm = if (distanceKm > 0.3) events.size / distanceKm else 0.0
        val score = (100.0 - share * 120.0 - perKm * 6.0).coerceIn(0.0, 100.0).toInt()
        return Result(rpm, events, threshold, share, if (cnt > 0) (sum / cnt).toInt() else 0, max, score)
    }
}
