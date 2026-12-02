package com.tvsdash.app.analytics

import com.tvsdash.app.analytics.RideMatcher.Pt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideMatcherTest {

    // A straight 1 km road heading east at Bengaluru's latitude.
    private val lat = 12.97
    private fun east(m: Double) = Pt(lat, 77.59 + m / (111_194.9 * Math.cos(Math.toRadians(lat))))

    @Test fun thinKeepsEndsAndSpacing() {
        val n = 101 // a point every 2 m over 200 m, one per second
        val lats = DoubleArray(n) { lat }
        val lons = DoubleArray(n) { east(it * 2.0).lon }
        val times = LongArray(n) { it * 1000L }
        val keep = RideMatcher.thin(lats, lons, times)
        assertEquals(0, keep.first())
        assertEquals(n - 1, keep.last())
        // Every 20 m (10 points) or 10 s (also 10 points here).
        assertTrue(keep.size in 10..12)
    }

    @Test fun thinKeepsAPointEveryTenSecondsWhenStopped() {
        val n = 61 // one minute standing still
        val keep = RideMatcher.thin(DoubleArray(n) { lat }, DoubleArray(n) { 77.59 }, LongArray(n) { it * 1000L })
        assertEquals(listOf(0, 10, 20, 30, 40, 50, 60), keep)
    }

    @Test fun cumulativeDistanceIsMetres() {
        val line = listOf(east(0.0), east(500.0), east(1000.0))
        val cum = RideMatcher.cumulative(line)
        assertEquals(500.0, cum[1], 1.0)
        assertEquals(1000.0, cum[2], 1.0)
    }

    @Test fun projectionPlacesOffsetPointsAlongTheRoad() {
        val line = listOf(east(0.0), east(1000.0))
        val cum = RideMatcher.cumulative(line)
        // GPS 12 m off the road at 250 m and 700 m.
        val off = 12.0 / 110_540.0
        val pts = listOf(Pt(lat + off, east(250.0).lon), Pt(lat - off, east(700.0).lon))
        val d = RideMatcher.projectMonotonic(line, cum, pts)
        assertEquals(250.0, d[0], 2.0)
        assertEquals(700.0, d[1], 2.0)
    }

    @Test fun projectionNeverGoesBackwards() {
        val line = listOf(east(0.0), east(1000.0))
        val cum = RideMatcher.cumulative(line)
        // A GPS jump backwards (drift while stopped) must not rewind the timeline.
        val d = RideMatcher.projectMonotonic(line, cum, listOf(east(400.0), east(380.0), east(600.0)))
        assertTrue(d[1] >= d[0])
        assertEquals(600.0, d[2], 2.0)
    }

    @Test fun outAndBackFollowsTheRideOrder() {
        // East 500 m, then back west over the same road.
        val line = listOf(east(0.0), east(500.0), east(0.0))
        val cum = RideMatcher.cumulative(line)
        val d = RideMatcher.projectMonotonic(line, cum, listOf(east(100.0), east(450.0), east(300.0), east(50.0)))
        assertArrayEquals(doubleArrayOf(100.0, 450.0, 700.0, 950.0), d, 3.0)
    }

    @Test fun stationaryDriftCannotLeapToTheReturnLeg() {
        // Out-and-back; while stopped at 450 m the GPS drifts 30 m back over
        // 10 s. The return leg also passes 420 m (at 580 m along the line), but
        // the time bound (10 s) allows that, so the earliest-wins rule must
        // hold the rider at 450 instead.
        val line = listOf(east(0.0), east(500.0), east(0.0))
        val cum = RideMatcher.cumulative(line)
        val d = RideMatcher.projectMonotonic(
            line, cum, listOf(east(450.0), east(420.0)), listOf(0L, 10_000L),
        )
        assertEquals(450.0, d[1], 3.0)
    }

    @Test fun gpsGapAllowsABigJumpWhenTimeAllows() {
        val line = listOf(east(0.0), east(3000.0))
        val cum = RideMatcher.cumulative(line)
        // 2 km gap in 60 s of lost signal: plausible at 120 km/h.
        val d = RideMatcher.projectMonotonic(line, cum, listOf(east(100.0), east(2100.0)), listOf(0L, 60_000L))
        assertEquals(2100.0, d[1], 3.0)
    }

    @Test fun decodesPolyline6() {
        // Google's documented example string, read at 6 decimal places instead of 5.
        val pts = RideMatcher.decodePolyline6("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, pts.size)
        assertEquals(3.85, pts[0].lat, 1e-9); assertEquals(-12.02, pts[0].lon, 1e-9)
        assertEquals(4.07, pts[1].lat, 1e-9); assertEquals(-12.095, pts[1].lon, 1e-9)
        assertEquals(4.3252, pts[2].lat, 1e-9); assertEquals(-12.6453, pts[2].lon, 1e-9)
    }

    @Test fun parsesEveryLegOfATrace() {
        val json = """{"trip":{"legs":[{"shape":"_p~iF~ps|U_ulLnnqC"},{"shape":"_mqNvxq`@"}],"status":0}}"""
        val pts = RideMatcher.parseTrace(json)!!
        assertEquals(3, pts.size)
    }

    @Test fun traceErrorIsNull() {
        assertNull(RideMatcher.parseTrace("""{"error_code":442,"error":"No path could be found for input"}"""))
    }

    @Test fun spacedDropsStationaryJitter() {
        // 60 points jittering within 5 m, then 10 points 30 m apart.
        val lats = DoubleArray(70) { if (it < 60) lat + (it % 3) * 2e-5 else lat }
        val lons = DoubleArray(70) { if (it < 60) 77.59 else east((it - 59) * 30.0).lon }
        val pts = RideMatcher.spaced(lats, lons, 20.0)
        assertTrue("jitter should collapse, got ${pts.size}", pts.size <= 12)
    }

    @Test fun resumesFromTheLastPointNearTheMatchedEnd() {
        val pts = listOf(east(0.0), east(100.0), east(200.0), east(300.0), east(400.0))
        assertEquals(2, RideMatcher.furthestNear(pts, east(210.0), 40.0))
    }
}
