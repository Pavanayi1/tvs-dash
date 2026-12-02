package com.tvsdash.app.ui.screens

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import com.tvsdash.app.analytics.GpxParser
import com.tvsdash.app.analytics.RideMatcher
import com.tvsdash.app.analytics.RideSeriesBuilder
import com.tvsdash.app.analytics.RideVideoEncoder
import com.tvsdash.app.logging.AppLogger
import com.tvsdash.app.ui.theme.Barlow
import com.tvsdash.app.ui.theme.BarlowCondensed
import com.tvsdash.app.ui.theme.JetBrainsMono
import com.tvsdash.app.ui.theme.Ktm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Cinematic 3D replay of one ride (PROTOTYPE).
 *
 * The 3D map itself is a web page (assets/cinematic) running MapLibre in a
 * WebView: terrain, 3D buildings, the road-snapped route glowing or coloured
 * by speed, a 3D arrow and a chase camera. This screen loads the ride, snaps
 * it to roads, hands it to the page, draws the controls, and turns the page's
 * rendered frames into an MP4 saved to Movies/Navigator.
 */
@Composable
fun CinematicRideScreen(file: File, onBack: () -> Unit) {
    val context = LocalContext.current

    var status by remember(file) { mutableStateOf("Loading the ride…") }
    var rideJson by remember(file) { mutableStateOf<String?>(null) }
    var note by remember(file) { mutableStateOf("") }
    var ready by remember(file) { mutableStateOf(false) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var hud by remember { mutableStateOf<JSONObject?>(null) }
    var playing by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf("glow") }
    var satellite by remember { mutableStateOf(true) }
    var terrainX by remember { mutableStateOf(2.5f) }
    var renderProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var savedUri by remember { mutableStateOf<Uri?>(null) }
    var savedName by remember { mutableStateOf("") }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var askFps by remember { mutableStateOf(false) }

    LaunchedEffect(file) {
        val built = withContext(Dispatchers.IO) {
            runCatching {
                val series = RideSeriesBuilder.build(GpxParser.parse(file)) ?: return@runCatching null
                status = "Snapping your track to the roads…"
                val path = RideMatcher.build(series, file, File(context.cacheDir, "cinematic"), snap = true) { status = it }
                val title = SimpleDateFormat("d MMM yyyy · HH:mm", Locale.getDefault())
                    .format(Date(series.timesMs.first()))
                path.note to RideMatcher.toJson(path, title)
            }.onFailure { AppLogger.log("Cinematic", "!! build failed: $it") }.getOrNull()
        }
        if (built == null) {
            error = "Couldn't read this ride (not enough GPS points)."
        } else {
            note = built.first
            status = "Loading the 3D map…"
            rideJson = built.second
        }
    }

    val main = remember { Handler(Looper.getMainLooper()) }
    val bridge = remember(file) {
        CinematicBridge(
            context = context.applicationContext,
            // The page reads the base map and terrain exaggeration once, at load,
            // because trees, water and clouds are built on the exaggerated ground.
            ride = {
                val raw = rideJson ?: "{}"
                runCatching {
                    JSONObject(raw).put("exaggeration", terrainX.toDouble())
                        .put("base", if (satellite) "satellite" else "dark").toString()
                }.getOrDefault(raw)
            },
            onReady = { main.post { ready = true } },
            onState = { s -> main.post { hud = s; playing = s.optBoolean("playing"); mode = s.optString("mode", mode) } },
            onError = { m -> main.post { error = m } },
            onProgress = { done, total -> main.post { renderProgress = if (total > 0) done to total else null } },
            onSaved = { uri, name -> main.post { savedUri = uri; savedName = name; renderProgress = null } },
        )
    }

    DisposableEffect(file) {
        onDispose {
            webView?.evaluateJavascript("window.cinematic && cinematic.cancelRender()", null)
            bridge.abort()
            webView?.destroy()
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF060709))) {
        if (rideJson != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> createCinematicWebView(ctx, bridge).also { webView = it } },
            )
        }

        // Status / error, centred until the map is ready.
        if (!ready || error != null) {
            Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    error ?: status,
                    color = if (error != null) Ktm.Danger else Color(0xCCFFFFFF),
                    fontFamily = Barlow, fontSize = 15.sp,
                )
            }
        }

        // Top bar.
        Row(
            Modifier.fillMaxWidth().systemBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Pill("‹ BACK") { onBack() }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("CINEMATIC 3D", color = Color.White, fontFamily = BarlowCondensed,
                    fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic, fontSize = 20.sp)
                if (note.isNotBlank()) {
                    Text(note + " · prototype", color = Color(0x99FFFFFF), fontFamily = JetBrainsMono, fontSize = 10.sp)
                }
            }
        }

        // Bottom controls.
        if (ready && error == null) {
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6060709), Color(0xFF060709))))
                    .systemBarsPadding()
                    .padding(horizontal = 16.dp).padding(top = 28.dp, bottom = 12.dp),
            ) {
                val h = hud
                if (h != null) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(h.optInt("speed").toString(), color = Color.White, fontFamily = BarlowCondensed,
                            fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic, fontSize = 40.sp)
                        Text(" KM/H", color = Ktm.Orange, fontFamily = BarlowCondensed,
                            fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(bottom = 8.dp))
                        Spacer(Modifier.weight(1f))
                        Text(
                            "%.1f / %.1f km  %s".format(Locale.US, h.optDouble("distKm"), h.optDouble("totalKm"),
                                clock(h.optLong("timeMs"))),
                            color = Color(0xCCFFFFFF), fontFamily = JetBrainsMono, fontSize = 12.sp,
                            modifier = Modifier.padding(bottom = 10.dp),
                        )
                    }
                }

                val rp = renderProgress
                if (rp != null) {
                    Text("Rendering frame ${rp.first} of ${rp.second}", color = Color.White,
                        fontFamily = Barlow, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { rp.first.toFloat() / rp.second },
                        color = Ktm.Orange, trackColor = Color(0x33FFFFFF),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    Pill("CANCEL RENDER") { webView?.evaluateJavascript("cinematic.cancelRender()", null) }
                } else {
                    val film = h?.optDouble("film") ?: 1.0
                    Slider(
                        value = ((h?.optDouble("t") ?: 0.0) / film).toFloat().coerceIn(0f, 1f),
                        onValueChange = { f ->
                            webView?.evaluateJavascript("cinematic.pause();cinematic.seek($f)", null)
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = Ktm.Orange, activeTrackColor = Ktm.Orange, inactiveTrackColor = Color(0x33FFFFFF),
                        ),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill(if (playing) "❚❚ PAUSE" else "▶ PLAY", filled = true) {
                            webView?.evaluateJavascript(if (playing) "cinematic.pause()" else "cinematic.play()", null)
                        }
                        Pill("GLOW", selected = mode == "glow") {
                            mode = "glow"; webView?.evaluateJavascript("cinematic.setMode('glow')", null)
                        }
                        Pill("HEATMAP", selected = mode == "heat") {
                            mode = "heat"; webView?.evaluateJavascript("cinematic.setMode('heat')", null)
                        }
                        Spacer(Modifier.weight(1f))
                        Pill(if (askFps) "✕" else "● RENDER") { askFps = !askFps }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("SATELLITE", selected = satellite) {
                            satellite = true; webView?.evaluateJavascript("cinematic.setBase('satellite')", null)
                        }
                        Pill("DARK MAP", selected = !satellite) {
                            satellite = false; webView?.evaluateJavascript("cinematic.setBase('dark')", null)
                        }
                        Spacer(Modifier.weight(1f))
                        // Hills exaggerated for drama: 1x is true height.
                        Pill("TERRAIN ${if (terrainX % 1f == 0f) terrainX.toInt().toString() else terrainX.toString()}×") {
                            terrainX = when (terrainX) { 1f -> 2.5f; 2.5f -> 4f; else -> 1f }
                            // Rebuilds the scene at the new height (terrain, trees, water, clouds).
                            ready = false; hud = null; playing = false
                            webView?.reload()
                        }
                    }
                    if (askFps) {
                        // Every frame waits for its map tiles, so a render takes
                        // minutes; 15 fps halves that for a first look.
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Render video:", color = Color(0xCCFFFFFF), fontFamily = Barlow, fontSize = 13.sp)
                            Pill("15 FPS · QUICK") {
                                askFps = false; savedUri = null
                                webView?.evaluateJavascript("cinematic.render(15)", null)
                            }
                            Pill("30 FPS · SMOOTH", filled = true) {
                                askFps = false; savedUri = null
                                webView?.evaluateJavascript("cinematic.render(30)", null)
                            }
                        }
                    }
                    if (mode == "heat") {
                        Spacer(Modifier.height(10.dp))
                        SpeedLegend()
                    }
                    val uri = savedUri
                    if (uri != null) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Saved: $savedName", color = Color(0xCCFFFFFF), fontFamily = Barlow, fontSize = 13.sp,
                                modifier = Modifier.weight(1f))
                            Pill("OPEN") {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Pill(text: String, filled: Boolean = false, selected: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(3.dp)
    Box(
        Modifier.clip(shape)
            .background(if (filled) Ktm.Orange else if (selected) Color(0x33FF6A00) else Color(0x66000000))
            .border(1.dp, if (filled || selected) Ktm.Orange else Color(0x55FFFFFF), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(text, color = if (filled) Color.Black else Color.White, fontFamily = BarlowCondensed,
            fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.2.sp)
    }
}

/** Mirrors SPEED_STOPS in cinematic.js. */
@Composable
private fun SpeedLegend() {
    val stops = listOf(0 to 0xFFE5383B, 15 to 0xFFF77F00, 30 to 0xFFFCBF49, 50 to 0xFF57CC99, 80 to 0xFF22D3EE)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        stops.forEach { (kmh, c) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(Color(c)))
                Text(" ${kmh}${if (kmh == 80) "+" else ""}", color = Color(0xCCFFFFFF), fontFamily = JetBrainsMono, fontSize = 11.sp)
            }
        }
        Text("km/h", color = Color(0x88FFFFFF), fontFamily = JetBrainsMono, fontSize = 11.sp)
    }
}

private fun clock(ms: Long): String =
    if (ms <= 0) "" else SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

@SuppressLint("SetJavaScriptEnabled")
private fun createCinematicWebView(context: Context, bridge: CinematicBridge): WebView {
    // https://appassets.androidplatform.net/assets/... is served from the APK's
    // assets, so the page has a proper origin for MapLibre's web workers.
    val loader = WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
        .build()
    // Debug builds only: lets Chrome DevTools inspect the 3D page.
    if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
        WebView.setWebContentsDebuggingEnabled(true)
    }
    return WebView(context).apply {
        // Without explicit MATCH_PARENT a WebView in Compose sizes to its
        // content: the page's viewport is then 0 px tall, "height: 100%"
        // resolves to nothing, and the map canvas renders into a void.
        layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setBackgroundColor(android.graphics.Color.rgb(6, 7, 9))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        addJavascriptInterface(bridge, "NavigatorBridge")
        loadUrl("https://appassets.androidplatform.net/assets/cinematic/index.html")
    }
}

/**
 * What the 3D page calls. JavaScript-interface methods run on WebView's own
 * background thread, one call at a time, so the encoder lives entirely on that
 * thread; the page waits for each onRenderFrame to return before drawing the
 * next frame, which keeps encoding in step without a queue.
 */
private class CinematicBridge(
    private val context: Context,
    private val ride: () -> String,
    private val onReady: () -> Unit,
    private val onState: (JSONObject) -> Unit,
    private val onError: (String) -> Unit,
    private val onProgress: (Int, Int) -> Unit,
    private val onSaved: (Uri?, String) -> Unit,
) {
    private var encoder: RideVideoEncoder? = null
    private var outFile: File? = null
    private var total = 0
    private var title = ""

    @JavascriptInterface fun getRide(): String = ride().also {
        title = runCatching { JSONObject(it).optString("title") }.getOrDefault("")
    }

    @JavascriptInterface fun onReady(info: String) { AppLogger.log("Cinematic", "ready $info"); onReady() }
    @JavascriptInterface fun onState(json: String) { runCatching { onState(JSONObject(json)) } }
    @JavascriptInterface fun onError(message: String) { AppLogger.log("Cinematic", "!! $message"); onError(message) }
    @JavascriptInterface fun log(message: String) { AppLogger.log("Cinematic", message) }

    @JavascriptInterface
    @Synchronized
    fun onRenderStart(frames: Int, fps: Int, canvasW: Int, canvasH: Int): Boolean {
        abort()
        return runCatching {
            val f = File(context.cacheDir, "cinematic_render_${System.currentTimeMillis()}.mp4")
            encoder = RideVideoEncoder(f, fps)
            outFile = f
            total = frames
            AppLogger.log("Cinematic", "render start: $frames frames @ $fps fps from ${canvasW}x$canvasH")
            onProgress(0, frames)
            true
        }.getOrElse {
            onError("Couldn't start the video encoder: ${it.message}")
            false
        }
    }

    @JavascriptInterface
    @Synchronized
    fun onRenderFrame(index: Int, jpegBase64: String, hudJson: String): Boolean {
        val enc = encoder ?: return false
        return runCatching {
            val bytes = Base64.decode(jpegBase64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching false
            val h = JSONObject(hudJson)
            enc.addFrame(
                bmp,
                RideVideoEncoder.Hud(
                    speedKmh = h.optInt("speed"),
                    distKm = h.optDouble("distKm"),
                    totalKm = h.optDouble("totalKm"),
                    clock = clock(h.optLong("timeMs")),
                ),
                title,
            )
            bmp.recycle()
            if (index % 5 == 0 || index == total - 1) onProgress(index + 1, total)
            true
        }.getOrElse {
            AppLogger.log("Cinematic", "!! frame $index failed: $it")
            false
        }
    }

    @JavascriptInterface
    @Synchronized
    fun onRenderEnd(cancelled: Boolean) {
        val enc = encoder ?: return
        val f = outFile
        encoder = null
        if (cancelled || f == null) {
            enc.abort()
            onProgress(0, 0)
            return
        }
        val ok = runCatching { enc.finish() }.getOrDefault(false)
        if (!ok) { onError("The video came out empty."); return }
        val name = "Navigator_ride_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val uri = runCatching { saveToMovies(context, f, name) }
            .onFailure { AppLogger.log("Cinematic", "!! save failed: $it") }.getOrNull()
        f.delete()
        AppLogger.log("Cinematic", "render saved: $uri")
        onSaved(uri, if (uri != null) "Movies/Navigator/$name" else "(save failed)")
    }

    /** Drops any render in progress (screen closed). */
    @Synchronized
    fun abort() {
        encoder?.abort()
        encoder = null
        outFile = null
    }
}

/** Copies the finished MP4 into the shared Movies/Navigator folder. */
private fun saveToMovies(context: Context, src: File, name: String): Uri? {
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Navigator")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
    // Android 8-9: the app's own Movies folder (no storage permission needed).
    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Navigator").apply { mkdirs() }
    val dest = File(dir, name)
    src.copyTo(dest, overwrite = true)
    return androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", dest)
}
