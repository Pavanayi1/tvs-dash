package com.tvsdash.app.analytics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Running numbers for the Live Dash, fed by every TVS telemetry frame:
 * trip distance (odometer delta), ride time, moving average speed, high-rev
 * time/events, a live efficient-riding score, and live congestion.
 *
 * Congestion uses the same idea as [AdaptiveCongestion], live: free-flow is
 * the 85th-percentile speed of the last 3 minutes (so it adapts to wherever
 * you are riding - old city vs ring road), and you're SLOW/JAM when crawling
 * well under it with the engine loafing (low RPM).
 */
object LiveRideStats {

    /** Apache RTR redline used for the 70% high-rev line and gauge scale. */
    const val REDLINE_RPM = 10_000
    const val HIGH_REV_FRACTION = 0.70f
    val highRevRpm: Int get() = (REDLINE_RPM * HIGH_REV_FRACTION).toInt()

    enum class Traffic { MOVING, SLOW, JAM, UNKNOWN }

    data class Snapshot(
        val rideStartMs: Long = 0L,
        val tripKm: Double = 0.0,
        val avgMovingKmh: Int = 0,
        val maxKmh: Int = 0,
        val highRevEvents: Int = 0,
        val highRevShare: Float = 0f,
        val efficiencyScore: Int = 100,
        val traffic: Traffic = Traffic.UNKNOWN,
        val freeFlowKmh: Int = 0,
        /** True while RPM is above the high-rev line right now. */
        val revvingNow: Boolean = false,
        // ---- Fuel (from the cluster's own ECU frames; see TvsProtocol) ----
        /** Instant economy km/L from the 'G' frame; last known value (null until seen). */
        val instantMileageKmL: Double? = null,
        /** Current burn rate L/h = speed ÷ instant mileage (0 at a standstill or when not streaming). */
        val fuelRateLph: Double = 0.0,
        /** Litres used so far this ride (fuel-rate integrated over time). */
        val fuelUsedL: Double = 0.0,
        /** Distance-to-empty km from the 'C' frame; last known value. */
        val rangeKm: Int? = null,
        /** Fuel tank bars from the 'F' frame; last known value. */
        val fuelBars: Int? = null,
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    private var startOdo: Int? = null
    private var lastMs = 0L
    private var movingMs = 0L
    private var movingKmAcc = 0.0
    private var onMs = 0L
    private var highMs = 0L
    private var inHigh = false
    private var highStartMs = 0L
    private var fuelUsedAcc = 0.0
    private val window = ArrayDeque<Pair<Long, Int>>() // (time, speed) last 3 min
    private val shortWin = ArrayDeque<Triple<Long, Int, Int>>() // (time, speed, rpm) last 30 s

    fun reset() {
        startOdo = null; lastMs = 0L; movingMs = 0L; movingKmAcc = 0.0; onMs = 0L; highMs = 0L
        inHigh = false; fuelUsedAcc = 0.0; window.clear(); shortWin.clear(); _state.value = Snapshot()
    }

    @Synchronized
    fun onTelemetry(
        speed: Int?, rpm: Int?, odoKm: Int?, now: Long,
        mileageKmL: Double? = null, dteKm: Int? = null, fuelBars: Int? = null,
    ) {
        val s0 = _state.value
        var s = s0
        if (s.rideStartMs == 0L) s = s.copy(rideStartMs = now)
        if (odoKm != null && odoKm > 0) {
            if (startOdo == null) startOdo = odoKm
            s = s.copy(tripKm = (odoKm - (startOdo ?: odoKm)).toDouble())
        }
        val dt = if (lastMs == 0L) 0L else (now - lastMs).coerceIn(0L, 5_000L)
        lastMs = now
        val v = speed ?: 0
        val r = rpm ?: 0
        if (v > 3) { movingMs += dt; movingKmAcc += v * dt / 3_600_000.0 }
        // Odometer only ticks per km: fall back to integrated speed for short trips.
        if (s.tripKm < movingKmAcc) s = s.copy(tripKm = movingKmAcc)
        if (r > 300) onMs += dt
        val high = r > highRevRpm
        if (high) {
            highMs += dt
            if (!inHigh) { inHigh = true; highStartMs = now }
        } else if (inHigh) {
            inHigh = false
            if (now - highStartMs >= 1_500) s = s.copy(highRevEvents = s.highRevEvents + 1)
        }
        val share = if (onMs > 0) highMs.toFloat() / onMs else 0f
        val perKm = if (s.tripKm > 0.3) s.highRevEvents / s.tripKm else 0.0
        val eff = (100.0 - share * 120.0 - perKm * 6.0).coerceIn(0.0, 100.0).toInt()

        // Fuel: burn rate L/h = speed(km/h) / mileage(km/L); integrate it for litres used.
        // Mileage comes straight from the cluster's 'G' frame when streaming (0 at a standstill).
        val mileage = mileageKmL ?: s.instantMileageKmL
        val fuelRate = if (mileage != null && mileage > 0.0 && v > 0) v / mileage else 0.0
        fuelUsedAcc += fuelRate * dt / 3_600_000.0

        window.addLast(now to v); while (window.isNotEmpty() && now - window.first().first > 180_000) window.removeFirst()
        shortWin.addLast(Triple(now, v, r)); while (shortWin.isNotEmpty() && now - shortWin.first().first > 30_000) shortWin.removeFirst()
        val moving = window.map { it.second }.filter { it > 3 }.sorted()
        val freeFlow = if (moving.size >= 10) moving[(moving.size * 0.85).toInt().coerceAtMost(moving.size - 1)].coerceIn(18, 90) else 0
        val traffic = when {
            freeFlow == 0 || shortWin.size < 5 -> Traffic.UNKNOWN
            else -> {
                val avgV = shortWin.map { it.second }.average()
                val avgR = shortWin.map { it.third }.average()
                val loafing = avgR < REDLINE_RPM * 0.40
                when {
                    avgV < 4 && loafing && avgR > 300 -> Traffic.JAM
                    avgV < freeFlow * 0.40 && loafing -> Traffic.SLOW
                    else -> Traffic.MOVING
                }
            }
        }
        _state.value = s.copy(
            avgMovingKmh = if (movingMs > 0) (movingKmAcc / (movingMs / 3_600_000.0)).toInt() else 0,
            maxKmh = maxOf(s.maxKmh, v),
            highRevShare = share,
            efficiencyScore = eff,
            traffic = traffic,
            freeFlowKmh = freeFlow,
            revvingNow = high,
            instantMileageKmL = mileageKmL ?: s.instantMileageKmL,
            fuelRateLph = fuelRate,
            fuelUsedL = fuelUsedAcc,
            rangeKm = dteKm ?: s.rangeKm,
            fuelBars = fuelBars ?: s.fuelBars,
        )
    }
}
