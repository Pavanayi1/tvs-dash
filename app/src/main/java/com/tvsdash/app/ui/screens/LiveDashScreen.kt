package com.tvsdash.app.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tvsdash.app.analytics.LiveRideStats
import com.tvsdash.app.ble.DashBleService
import com.tvsdash.app.ui.components.TurnIconGlyph
import com.tvsdash.app.ui.theme.Barlow
import com.tvsdash.app.ui.theme.BarlowCondensed
import com.tvsdash.app.ui.theme.JetBrainsMono
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Bg = Color(0xFF07080A)
private val Card = Color(0xFF111318)
private val Line = Color(0xFF1E2128)
private val Txt2 = Color(0xFF8A9099)
private val Txt3 = Color(0xFF555B64)
private val Red = Color(0xFFE5242B)
private val Amber = Color(0xFFFFB020)
private val Mint = Color(0xFF2FD38A)
private const val RPM_MAX = 11_000
private const val SEGMENTS = 36

/**
 * Live Dash, TVS edition. Navigation-first: the next turn is the biggest
 * thing on screen; speed + gear are the second read; RPM is a segmented LED
 * bar that turns red past the 70% line; ride stats and the message ticker are
 * quiet underneath. Fuel (economy / burn rate / used / range) comes from the
 * cluster's own ECU frames and appears once it starts streaming them.
 */
@Composable
fun LiveDashScreen(onBack: () -> Unit) {
    val t by DashBleService.tvsTelemetry.collectAsState()
    val conn by DashBleService.connectionState.collectAsState()
    val stats by LiveRideStats.state.collectAsState()
    val nav by com.tvsdash.app.notifications.NotificationRepository.navGuidance.collectAsState()
    val notifs by com.tvsdash.app.notifications.NotificationRepository.entries.collectAsState()
    val np by com.tvsdash.app.audio.NowPlayingRepository.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    val weather = remember(now / 60_000) { com.tvsdash.app.weather.WeatherProvider.cached() }
    val live = conn == DashBleService.ConnectionState.AUTHENTICATED && now - t.lastRxMs < 5_000
    val glow by animateColorAsState(if (stats.revvingNow) Red.copy(alpha = 0.22f) else Color.Transparent, tween(300), label = "glow")

    val ticker = buildList {
        notifs.firstOrNull()?.let { add("${it.title}: ${it.text}") }
        np?.let { add("♪ ${it.title}${if (it.artist.isNotBlank()) " · ${it.artist}" else ""}") }
    }.joinToString("        ")

    BoxWithConstraints(
        Modifier.fillMaxSize().background(Bg)
            .background(Brush.verticalGradient(listOf(glow, Color.Transparent), endY = 700f))
            .systemBarsPadding()
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        val landscape = maxWidth > maxHeight
        Column(Modifier.fillMaxSize()) {
            Header(live, weather, now, onBack)
            Spacer(Modifier.height(14.dp))
            RpmBar(t.rpm ?: 0)
            Spacer(Modifier.height(6.dp))
            if (landscape) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                        SpeedGear(t.speedKmh ?: 0, t.gear, t.rpm ?: 0, live, big = 150)
                        Spacer(Modifier.height(10.dp))
                        StatsRow(stats, t.odometerKm, now)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        NavCard(nav, Modifier.weight(1f))
                        BottomRow(ticker, stats.traffic)
                    }
                }
            } else {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    SpeedGear(t.speedKmh ?: 0, t.gear, t.rpm ?: 0, live, big = 132)
                }
                StatsRow(stats, t.odometerKm, now)
                Spacer(Modifier.height(12.dp))
                NavCard(nav, Modifier.fillMaxWidth().height(170.dp))
                Spacer(Modifier.height(10.dp))
                BottomRow(ticker, stats.traffic)
            }
        }
    }
}

@Composable
private fun Header(live: Boolean, weather: com.tvsdash.app.weather.WeatherProvider.WeatherInfo?, now: Long, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(Card).clickable(onClick = onBack),
            contentAlignment = Alignment.Center,
        ) { Text("‹", color = Color.White, fontSize = 22.sp) }
        Spacer(Modifier.width(12.dp))
        Column {
            Text("NAVIGATOR", color = Color.White, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold,
                fontStyle = FontStyle.Italic, fontSize = 17.sp, lineHeight = 17.sp)
            Text("TVS", color = Red, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 3.sp)
        }
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(7.dp).clip(CircleShape).background(if (live) Mint else Txt3))
        Text(if (live) "  LIVE" else "  OFFLINE", color = if (live) Mint else Txt3, fontFamily = JetBrainsMono, fontSize = 11.sp)
        weather?.let {
            Text("   ${it.tempC}°", color = Color.White, fontFamily = Barlow, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(" ${it.condition}", color = Txt2, fontFamily = Barlow, fontSize = 12.sp, maxLines = 1)
        }
        Text("   " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(now)),
            color = Color.White, fontFamily = JetBrainsMono, fontSize = 14.sp)
    }
}

/** LED-style segmented tachometer; segments past the 70% line light red. */
@Composable
private fun RpmBar(rpm: Int) {
    val frac by animateFloatAsState((rpm.coerceIn(0, RPM_MAX)).toFloat() / RPM_MAX, tween(180), label = "rpm")
    val redFrom = LiveRideStats.highRevRpm.toFloat() / RPM_MAX
    Column {
        Canvas(Modifier.fillMaxWidth().height(22.dp)) {
            val gap = 3.dp.toPx()
            val w = (size.width - gap * (SEGMENTS - 1)) / SEGMENTS
            for (i in 0 until SEGMENTS) {
                val pos = (i + 1f) / SEGMENTS
                val lit = pos <= frac + 0.0001f
                val base = when {
                    pos > redFrom -> Red
                    pos > redFrom - 0.15f -> Amber
                    else -> Color.White
                }
                // Bars rise toward the red zone, like a modern TFT tach.
                val h = size.height * (0.45f + 0.55f * pos)
                drawRoundRect(
                    if (lit) base else base.copy(alpha = 0.10f),
                    topLeft = Offset(i * (w + gap), size.height - h),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(2.dp.toPx()),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 3.dp)) {
            Text("0", color = Txt3, fontFamily = JetBrainsMono, fontSize = 9.sp)
            Spacer(Modifier.weight(1f))
            Text("×1000 RPM", color = Txt3, fontFamily = JetBrainsMono, fontSize = 9.sp)
            Spacer(Modifier.weight(1f))
            Text("${RPM_MAX / 1000}", color = Red.copy(alpha = 0.7f), fontFamily = JetBrainsMono, fontSize = 9.sp)
        }
    }
}

@Composable
private fun SpeedGear(speed: Int, gear: Int?, rpm: Int, live: Boolean, big: Int) {
    val high = rpm > LiveRideStats.highRevRpm
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
        Column(horizontalAlignment = Alignment.End) {
            Text("$speed", color = if (live) Color.White else Txt3, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold,
                fontSize = big.sp, lineHeight = big.sp, letterSpacing = (-2).sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("KM/H", color = Txt2, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 2.sp)
                Spacer(Modifier.width(10.dp))
                Text("%,d rpm".format(rpm), color = if (high) Red else Txt2, fontFamily = JetBrainsMono, fontSize = 12.sp)
            }
        }
        Spacer(Modifier.width(22.dp))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(78.dp).clip(RoundedCornerShape(20.dp))
                    .background(if (gear == 0) Mint.copy(alpha = 0.12f) else Card)
                    .border(1.5.dp, if (gear == 0) Mint else if (high) Red else Line, RoundedCornerShape(20.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(gear?.let { if (it == 0) "N" else "$it" } ?: "–", color = if (gear == 0) Mint else Color.White,
                    fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 48.sp)
            }
            Text("GEAR", color = Txt3, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 10.sp,
                letterSpacing = 2.sp, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun StatsRow(s: LiveRideStats.Snapshot, odo: Int?, now: Long) {
    val sec = if (s.rideStartMs > 0) (now - s.rideStartMs) / 1000 else 0
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Stat("TRIP", "%.1f".format(s.tripKm), "km", Modifier.weight(1f))
        Divider()
        Stat("TIME", "%d:%02d".format(sec / 3600, sec / 60 % 60), "h", Modifier.weight(1f))
        Divider()
        Stat("AVG", "${s.avgMovingKmh}", "km/h", Modifier.weight(1f))
        Divider()
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            EcoRing(s.efficiencyScore)
            Text("ECO", color = Txt3, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 1.5.sp)
        }
    }
    odo?.let {
        Text("ODO %,d km · %d high-rev".format(it, s.highRevEvents), color = Txt3, fontFamily = JetBrainsMono, fontSize = 10.sp,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    }
    // Fuel, straight from the cluster's own ECU frames - only shown once it streams them.
    if (s.instantMileageKmL != null || s.rangeKm != null || s.fuelBars != null) FuelRow(s)
}

@Composable
private fun FuelRow(s: LiveRideStats.Snapshot) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(16.dp)).background(Card).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Stat("ECONOMY", s.instantMileageKmL?.let { "%.1f".format(it) } ?: "—", "km/L", Modifier.weight(1f))
        Divider()
        Stat("RATE", "%.1f".format(s.fuelRateLph), "L/h", Modifier.weight(1f))
        Divider()
        Stat("USED", "%.2f".format(s.fuelUsedL), "L", Modifier.weight(1f))
        Divider()
        Stat("RANGE", s.rangeKm?.let { "$it" } ?: "—", "km", Modifier.weight(1f))
    }
    Text(
        "fuel from the cluster ECU · mileage provisional until checked on a ride" +
            (s.fuelBars?.let { " · tank ${it} bars" } ?: ""),
        color = Txt3, fontFamily = JetBrainsMono, fontSize = 9.sp,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    )
}

@Composable
private fun Stat(label: String, value: String, unit: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, color = Color.White, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 22.sp)
            Text(" $unit", color = Txt2, fontFamily = Barlow, fontSize = 10.sp, modifier = Modifier.padding(bottom = 2.dp))
        }
        Text(label, color = Txt3, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 1.5.sp)
    }
}

@Composable
private fun Divider() = Box(Modifier.width(1.dp).height(30.dp).background(Line))

@Composable
private fun EcoRing(score: Int) {
    val c = when { score >= 80 -> Mint; score >= 55 -> Amber; else -> Red }
    Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            drawArc(Line, -90f, 360f, false, style = Stroke(3.dp.toPx()))
            drawArc(c, -90f, 360f * score / 100f, false, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
        }
        Text("$score", color = Color.White, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

/** The hero: next maneuver, distance, road - what the dash itself is showing. */
@Composable
private fun NavCard(nav: com.tvsdash.app.notifications.NotificationRepository.NavGuidance?, modifier: Modifier) {
    val context = LocalContext.current
    Row(
        modifier.clip(RoundedCornerShape(22.dp))
            .background(Brush.horizontalGradient(listOf(Color(0xFF1A0C0D), Card)))
            .border(1.dp, if (nav != null) Red.copy(alpha = 0.45f) else Line, RoundedCornerShape(22.dp))
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (nav == null) {
            Column(Modifier.weight(1f)) {
                Text("No active route", color = Color.White, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                Text("Start navigation in Google Maps - turns mirror to your dash.", color = Txt2, fontFamily = Barlow, fontSize = 13.sp)
            }
            Text("MAPS ›", color = Red, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable {
                    context.packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
                        ?.let { runCatching { context.startActivity(it) } }
                }.padding(10.dp))
            return@Row
        }
        Box(Modifier.size(84.dp).clip(RoundedCornerShape(18.dp)).background(Red), contentAlignment = Alignment.Center) {
            nav.turnIcon?.let { TurnIconGlyph(it, size = 60.dp, color = Color.White) }
                ?: Text("↑", color = Color.White, fontSize = 44.sp)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(nav.distance ?: "", color = Color.White, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold,
                fontSize = 40.sp, lineHeight = 40.sp)
            Text(nav.road ?: nav.maneuver ?: "", color = Color(0xFFD7DAE0), fontFamily = Barlow, fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(nav.eta?.let { "ETA $it" }, nav.remaining).joinToString("  ·  ")
            if (meta.isNotBlank()) Text(meta, color = Txt2, fontFamily = JetBrainsMono, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun BottomRow(ticker: String, traffic: LiveRideStats.Traffic) {
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(14.dp)).background(Card).padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(ticker.ifBlank { "All quiet" }, color = if (ticker.isBlank()) Txt3 else Color.White, fontFamily = Barlow,
                fontSize = 13.sp, maxLines = 1, modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE))
        }
        Spacer(Modifier.width(8.dp))
        val (label, color) = when (traffic) {
            LiveRideStats.Traffic.MOVING -> "MOVING" to Mint
            LiveRideStats.Traffic.SLOW -> "SLOW" to Amber
            LiveRideStats.Traffic.JAM -> "JAM" to Red
            LiveRideStats.Traffic.UNKNOWN -> "TRAFFIC –" to Txt3
        }
        Row(
            Modifier.fillMaxHeight().clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(color))
            Text("  $label", color = color, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold, fontSize = 14.sp, letterSpacing = 1.sp)
        }
    }
}
