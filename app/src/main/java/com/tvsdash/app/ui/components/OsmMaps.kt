package com.tvsdash.app.ui.components

import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.osmdroid.config.Configuration
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline

/**
 * Open maps (no API key): osmdroid on dark OpenStreetMap or Esri satellite,
 * replacing the Google map whose key is locked to the KTM app. Everything we
 * draw is our own data - speed-coloured track, detected traffic, high-rev and
 * harsh-accel markers, the replay puck and the multi-ride heat layer.
 * (Google's live traffic layer has no free open equivalent.)
 */
// CARTO's basemaps now require a key, so: standard OpenStreetMap tiles
// (keyless; app user-agent set per the OSM tile policy), colour-inverted and
// dimmed into a dark map that matches the app.
private val OsmTiles = org.osmdroid.tileprovider.tilesource.TileSourceFactory.MAPNIK

private val DarkFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
    // invert, then pull toward a cool dark grey so roads read as light lines on near-black
    set(floatArrayOf(
        -0.80f, 0f, 0f, 0f, 215f,
        0f, -0.80f, 0f, 0f, 218f,
        0f, 0f, -0.78f, 0f, 228f,
        0f, 0f, 0f, 1f, 0f,
    ))
})

/**
 * Satellite: Esri World Imagery (keyless; attribution required). Esri serves
 * tiles as {z}/{y}/{x}, so the URL is built here rather than by XYTileSource.
 */
private val Satellite = object : org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase(
    "EsriWorldImagery", 0, 19, 256, "",
    arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/"),
    "Imagery © Esri, Maxar, Earthstar Geographics",
) {
    override fun getTileURLString(index: Long): String =
        baseUrl + org.osmdroid.util.MapTileIndex.getZoom(index) + "/" +
            org.osmdroid.util.MapTileIndex.getY(index) + "/" + org.osmdroid.util.MapTileIndex.getX(index)
}

/** Base layer shared by every map in the app this session: "map" (light, like the KTM app's Google map), "dark", "sat". */
private val layerMode = androidx.compose.runtime.mutableStateOf("map")

private fun MapView.applyLayer(mode: String) {
    when (mode) {
        "sat" -> { setTileSource(Satellite); overlayManager.tilesOverlay.setColorFilter(null) }
        "dark" -> { setTileSource(OsmTiles); overlayManager.tilesOverlay.setColorFilter(DarkFilter) }
        else -> { setTileSource(OsmTiles); overlayManager.tilesOverlay.setColorFilter(null) }
    }
    invalidate()
}

@Composable
private fun LayerToggle(map: MapView, modifier: Modifier) {
    val cur = layerMode.value
    androidx.compose.foundation.layout.Row(
        modifier
            .padding(8.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .background(Color(0xCC0B0C0E)),
    ) {
        for ((label, on) in listOf("MAP" to "map", "DARK" to "dark", "SATELLITE" to "sat")) {
            Text(
                label, color = if (cur == on) Color.White else Color.White.copy(alpha = 0.5f),
                fontSize = 11.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                modifier = Modifier
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                    .background(if (cur == on) Color(0xFFE5242B) else Color.Transparent)
                    .clickable { layerMode.value = on; map.applyLayer(on) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun rememberOsmMap(): MapView {
    val context = LocalContext.current
    val map = remember {
        Configuration.getInstance().apply {
            userAgentValue = context.packageName
            osmdroidBasePath = context.cacheDir.resolve("osmdroid")
            osmdroidTileCache = context.cacheDir.resolve("osmdroid/tiles")
        }
        MapView(context).apply {
            applyLayer(layerMode.value)
            overlayManager.tilesOverlay.loadingBackgroundColor = android.graphics.Color.parseColor("#0B0C0E")
            overlayManager.tilesOverlay.loadingLineColor = android.graphics.Color.parseColor("#0B0C0E")
            setMultiTouchControls(true)
            zoomController.setVisibility(org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER)
            isTilesScaledToDpi = true
            minZoomLevel = 3.0
            maxZoomLevel = 19.0
            setBackgroundColor(android.graphics.Color.parseColor("#0B0C0E"))
        }
    }
    DisposableEffect(map) {
        map.onResume()
        onDispose { map.onPause(); map.onDetach() }
    }
    return map
}

private fun MapView.fitTo(lats: List<Double>, lons: List<Double>) {
    if (lats.size < 2) { if (lats.isNotEmpty()) { controller.setZoom(16.0); controller.setCenter(GeoPoint(lats[0], lons[0])) }; return }
    val box = BoundingBox(lats.max(), lons.max(), lats.min(), lons.min()).increaseByScale(1.25f)
    addOnFirstLayoutListener { _, _, _, _, _ -> zoomToBoundingBox(box, false, 40) }
    if (width > 0) zoomToBoundingBox(box, false, 40)
}

private fun line(points: List<GeoPoint>, color: Color, widthPx: Float): Polyline = Polyline().apply {
    setPoints(points)
    outlinePaint.color = color.toArgb()
    outlinePaint.strokeWidth = widthPx
    outlinePaint.strokeCap = Paint.Cap.ROUND
    outlinePaint.strokeJoin = Paint.Join.ROUND
    outlinePaint.isAntiAlias = true
    isGeodesic = false
    infoWindow = null
}

/** Glow = wide faint pass + crisp core, like the Google version's GlowPolyline. */
private fun MapView.addGlow(points: List<GeoPoint>, color: Color, d: Float) {
    if (points.size < 2) return
    overlays += line(points, color.copy(alpha = 0.25f), 16f * d)
    overlays += line(points, color.copy(alpha = 0.95f), 5f * d)
}

/** Filled dots (markers) drawn in screen space so they stay the same size at any zoom. */
private class DotsOverlay(
    private val pts: List<Pair<Double, Double>>,
    private val fill: Int,
    private val radiusPx: Float,
    private val ring: Int? = android.graphics.Color.WHITE,
    private val halo: Int? = null,
) : Overlay() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmp = android.graphics.Point()
    override fun draw(c: android.graphics.Canvas, map: MapView, shadow: Boolean) {
        if (shadow) return
        for ((lat, lon) in pts) {
            map.projection.toPixels(GeoPoint(lat, lon), tmp)
            halo?.let { p.color = it; c.drawCircle(tmp.x.toFloat(), tmp.y.toFloat(), radiusPx * 2.6f, p) }
            ring?.let { p.color = it; c.drawCircle(tmp.x.toFloat(), tmp.y.toFloat(), radiusPx + 2.5f, p) }
            p.color = fill; c.drawCircle(tmp.x.toFloat(), tmp.y.toFloat(), radiusPx, p)
        }
    }
}

/** The replay puck: halo + white disc + accent chevron rotated to the heading. */
private class PuckOverlay(private val d: Float) : Overlay() {
    var lat = 0.0; var lon = 0.0; var heading = 0f; var visible = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmp = android.graphics.Point()
    private val accent = Color(0xFFE5242B).toArgb()
    override fun draw(c: android.graphics.Canvas, map: MapView, shadow: Boolean) {
        if (shadow || !visible) return
        map.projection.toPixels(GeoPoint(lat, lon), tmp)
        val x = tmp.x.toFloat(); val y = tmp.y.toFloat()
        p.color = android.graphics.Color.argb(70, 229, 36, 43); c.drawCircle(x, y, 20f * d, p)
        p.color = android.graphics.Color.WHITE; c.drawCircle(x, y, 10f * d, p)
        c.save(); c.rotate(heading - map.mapOrientation, x, y)
        val path = android.graphics.Path().apply {
            moveTo(x, y - 7f * d); lineTo(x + 5.5f * d, y + 5f * d); lineTo(x, y + 2f * d); lineTo(x - 5.5f * d, y + 5f * d); close()
        }
        p.color = accent; c.drawPath(path, p)
        c.restore()
    }
}

@Composable
private fun Attribution() = Text(
    if (layerMode.value == "sat") "Imagery © Esri, Maxar, Earthstar Geographics" else "© OpenStreetMap contributors", color = Color.White.copy(alpha = 0.55f), fontSize = 9.sp,
    modifier = Modifier.padding(6.dp),
)

/** Single-ride map for the ride detail and analytics screens. */
@Composable
internal fun OsmTrackMap(
    geo: TrackGeo,
    scrubTimeMs: Long?,
    follow: Boolean,
    harshAccelPoints: List<Triple<Double, Double, Float>>,
    revPoints: List<Pair<Double, Double>>,
) {
    val map = rememberOsmMap()
    val d = LocalContext.current.resources.displayMetrics.density
    val puck = remember(map) { PuckOverlay(d) }
    val scrub = rememberEasedScrubPublic(geo, scrubTimeMs)
    // Build all static overlays once per ride.
    remember(geo, map, harshAccelPoints, revPoints) {
        map.overlays.clear()
        val pts = List(geo.lats.size) { GeoPoint(geo.lats[it], geo.lons[it]) }
        if (pts.size >= 2) {
            // Speed-coloured runs.
            var start = 0; var color = speedTrackColor(geo.speedsKmh[0])
            for (k in 1 until pts.size) {
                val c = speedTrackColor(geo.speedsKmh[k])
                if (c != color || k == pts.size - 1) {
                    map.overlays += line(pts.subList(start, k + 1), color, 5f * d)
                    start = k; color = c
                }
            }
            for (tr in geo.trafficRanges) {
                val lo = tr.range.first.coerceIn(0, pts.size - 1); val hi = tr.range.last.coerceIn(0, pts.size - 1)
                if (hi - lo >= 1) map.addGlow(pts.subList(lo, hi + 1), trafficColorPublic(tr.kind), d)
            }
        }
        if (harshAccelPoints.isNotEmpty()) map.overlays += DotsOverlay(
            harshAccelPoints.map { it.first to it.second }, AccelBlue.toArgb(), 5f * d, halo = AccelBlue.copy(alpha = 0.25f).toArgb(),
        )
        if (revPoints.isNotEmpty()) map.overlays += DotsOverlay(revPoints, RevRed.toArgb(), 5.5f * d, halo = RevRed.copy(alpha = 0.28f).toArgb())
        if (pts.isNotEmpty()) {
            map.overlays += DotsOverlay(listOf(geo.lats.first() to geo.lons.first()), Color(0xFF39D98A).toArgb(), 5f * d)
            map.overlays += DotsOverlay(listOf(geo.lats.last() to geo.lons.last()), Color(0xFFFF4B3A).toArgb(), 5f * d)
        }
        map.overlays += puck
        map.fitTo(geo.lats.toList(), geo.lons.toList())
        map.invalidate()
        0
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { map }, modifier = Modifier.fillMaxSize(), update = { mv ->
            if (scrub != null) {
                puck.visible = true; puck.lat = scrub.lat; puck.lon = scrub.lon; puck.heading = scrub.headingDeg
                if (follow) {
                    if (mv.zoomLevelDouble < 16.5) mv.controller.setZoom(17.0)
                    mv.controller.setCenter(GeoPoint(scrub.lat, scrub.lon))
                }
            } else puck.visible = false
            mv.invalidate()
        })
        Box(Modifier.align(Alignment.BottomEnd)) { Attribution() }
        LayerToggle(map, Modifier.align(Alignment.TopEnd))
    }
}

/** All-rides traffic map: faint routes, detected traffic glows, history heat and predicted-now cells. */
@Composable
internal fun OsmMultiRideMap(
    rides: List<TrackGeo>,
    predictedCells: List<com.tvsdash.app.analytics.TrafficPredictor.CellPrediction>,
    heatPoints: List<com.google.maps.android.heatmaps.WeightedLatLng>,
) {
    val map = rememberOsmMap()
    val d = LocalContext.current.resources.displayMetrics.density
    remember(rides, predictedCells, heatPoints, map) {
        map.overlays.clear()
        val lats = ArrayList<Double>(); val lons = ArrayList<Double>()
        for (r in rides) {
            val pts = List(r.lats.size) { GeoPoint(r.lats[it], r.lons[it]) }
            lats += r.lats.toList(); lons += r.lons.toList()
            if (pts.size < 2) continue
            map.overlays += line(pts, Color(0xFF4B9BFF).copy(alpha = 0.35f), 3f * d)
            for (tr in r.trafficRanges) {
                val lo = tr.range.first.coerceIn(0, pts.size - 1); val hi = tr.range.last.coerceIn(0, pts.size - 1)
                if (hi - lo >= 1) map.addGlow(pts.subList(lo, hi + 1), trafficColorPublic(tr.kind), d)
            }
        }
        // History heat: soft red discs on the exact traffic points (WeightedLatLng
        // stores a unit-world Mercator point; project it back to lat/lon).
        if (heatPoints.isNotEmpty()) {
            val proj = com.google.maps.android.projection.SphericalMercatorProjection(1.0)
            val heat = heatPoints.map { w -> proj.toLatLng(w.point).let { it.latitude to it.longitude } }
            map.overlays += DotsOverlay(heat, Color(0x33FF3B30).toArgb(), 9f * d, ring = null)
        }
        if (predictedCells.isNotEmpty()) {
            map.overlays += object : Overlay() {
                val p = Paint(Paint.ANTI_ALIAS_FLAG); val tmp = android.graphics.Point()
                override fun draw(c: android.graphics.Canvas, mv: MapView, shadow: Boolean) {
                    if (shadow) return
                    for (cell in predictedCells) {
                        mv.projection.toPixels(GeoPoint(cell.lat, cell.lon), tmp)
                        p.color = PredictedGlowRed.copy(alpha = 0.12f + cell.probability * 0.25f).toArgb()
                        c.drawCircle(tmp.x.toFloat(), tmp.y.toFloat(), 18f * d, p)
                        p.color = PredictedGlowRed.copy(alpha = 0.3f + cell.probability * 0.5f).toArgb()
                        c.drawCircle(tmp.x.toFloat(), tmp.y.toFloat(), 8f * d, p)
                    }
                }
            }
        }
        map.fitTo(lats, lons)
        map.invalidate()
        0
    }
    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { map }, modifier = Modifier.fillMaxSize())
        Box(Modifier.align(Alignment.BottomEnd)) { Attribution() }
        LayerToggle(map, Modifier.align(Alignment.TopEnd))
    }
}
