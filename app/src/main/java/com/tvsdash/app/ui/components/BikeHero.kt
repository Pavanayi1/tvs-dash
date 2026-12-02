package com.tvsdash.app.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tvsdash.app.R
import com.tvsdash.app.ui.theme.Brand

/**
 * The brand's white line-art bike (res/drawable-nodpi/hero_*.webp, generated
 * art cropped to the bike) and the card colour it sits on. The colour is
 * sampled from each image's own background so the art's edges vanish into the
 * card - keep the two in step if the images are ever regenerated.
 */
data class BikeArt(val drawable: Int, val cardColor: Color)

/**
 * Which TVS the rider has: its name, which dash protocol family its cluster
 * speaks, the accent colour the app re-skins to, and its two artworks - the
 * blueprint (picker) and the full-colour line art (picker reveal + home card).
 * Artwork is original, logo-free line art made for this app.
 *
 * [verified] = the cluster protocol has been confirmed on a real bike; the
 * others are read from the official app and still need a capture.
 */
enum class BikeModel(
    val id: String,
    val label: String,
    val short: String,
    val family: String,
    val accent: Color,
    val blueprint: Int,
    val art: Int,
    val verified: Boolean = false,
) {
    RTR_160("rtr160", "Apache RTR 160 4V", "RTR 160 4V", "N112", Color(0xFFE5242B), R.drawable.bp_apache_rtr_160_4v, R.drawable.art_apache_rtr_160_4v, verified = true),
    RTR_200("rtr200", "Apache RTR 200 4V", "RTR 200 4V", "N112", Color(0xFFE5242B), R.drawable.bp_apache_rtr_200_4v, R.drawable.art_apache_rtr_200_4v, verified = true),
    RTR_160_2V("rtr160_2v", "Apache RTR 160", "RTR 160", "U449", Color(0xFFE5242B), R.drawable.bp_apache_rtr_160, R.drawable.art_apache_rtr_160),
    RTR_180("rtr180", "Apache RTR 180", "RTR 180", "U449", Color(0xFFE5242B), R.drawable.bp_apache_rtr_180, R.drawable.art_apache_rtr_180),
    RTR_310("rtr310", "Apache RTR 310", "RTR 310", "U400", Color(0xFFD81E27), R.drawable.bp_apache_rtr_310, R.drawable.art_apache_rtr_310),
    RR_310("rr310", "Apache RR 310", "RR 310", "U399", Color(0xFFC8102E), R.drawable.bp_apache_rr_310, R.drawable.art_apache_rr_310),
    RONIN("ronin", "Ronin", "RONIN", "U368", Color(0xFFB4792E), R.drawable.bp_ronin, R.drawable.art_ronin),
    RAIDER_125("raider125", "Raider 125", "RAIDER 125", "N251", Color(0xFFF5A300), R.drawable.bp_raider_125, R.drawable.art_raider_125),
    NTORQ_125("ntorq125", "Ntorq 125", "NTORQ 125", "N251", Color(0xFFC6F000), R.drawable.bp_ntorq_125, R.drawable.art_ntorq_125),
    NTORQ_150("ntorq150", "Ntorq 150", "NTORQ 150", "N251", Color(0xFFC6F000), R.drawable.bp_ntorq_150, R.drawable.art_ntorq_150),
    NTORQ_CLASSIC("ntorq_classic", "Ntorq (2018)", "NTORQ 2018", "N251Spp", Color(0xFFC6F000), R.drawable.bp_ntorq_classic, R.drawable.art_ntorq_classic),
    JUPITER_125("jupiter125", "Jupiter 125", "JUPITER 125", "N251", Color(0xFF17A2B8), R.drawable.bp_jupiter_125, R.drawable.art_jupiter_125),
    IQUBE("iqube", "iQube", "iQUBE", "U408", Color(0xFF00D1C1), R.drawable.bp_iqube, R.drawable.art_iqube),
    TVS_X("tvsx", "TVS X", "X", "U546", Color(0xFF7A5CFF), R.drawable.bp_tvs_x, R.drawable.art_tvs_x);

    companion object {
        /** Unknown or unset (incl. old KTM ids) reads as the RTR 160 4V. */
        fun fromId(id: String?): BikeModel = entries.firstOrNull { it.id == id } ?: RTR_160
    }
}

/**
 * Decoded bitmaps, shared app-wide. `painterResource` decodes at every new
 * composition site - the brand picker's crossfade and each return to the home
 * screen paid a fresh WebP decode on the main thread (a dropped frame or two
 * on a slow phone). Decoding once and reusing the ImageBitmap removes that.
 */
object BikeBitmaps {
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, androidx.compose.ui.graphics.ImageBitmap>()

    fun get(context: android.content.Context, id: Int): androidx.compose.ui.graphics.ImageBitmap =
        cache.getOrPut(id) {
            android.graphics.BitmapFactory.decodeResource(context.resources, id)
                .asImageBitmap()
                .also { it.prepareToDraw() }
        }

    /** Warm the cache off the main thread at startup, so the first screen shows art immediately. */
    fun preload(context: android.content.Context) {
        val app = context.applicationContext
        Thread({
            listOf(R.drawable.hero_husqvarna, R.drawable.bike_husqvarna)
                .forEach { runCatching { get(app, it) } }
            // The rider's own bike first (home card), then every blueprint for the picker.
            val mine = BikeModel.fromId(app.getSharedPreferences("navigator_pairing", 0).getString("bike_model", null))
            runCatching { get(app, mine.art) }
            BikeModel.entries.forEach { runCatching { get(app, it.blueprint) } }
        }, "bike-art-preload").start()
    }
}

fun bikeArtFor(brand: Brand, model: BikeModel = BikeModel.RTR_160): BikeArt = when (brand) {
    Brand.HUSQVARNA -> BikeArt(R.drawable.hero_husqvarna, Color(0xFF0A162A))
    // The Duke art has a transparent background, so it sits on the same card.
    // The picked model's own colour line art (transparent background).
    Brand.KTM -> BikeArt(model.art, Color(0xFF060709))
}

/**
 * A small "virtual studio" for the bike, anime-style: a bright white infinity
 * cove spotlit where the bike stands, a floor glow and a soft contact shadow
 * under the wheels, fading out into the app's dark at the edges, with faint
 * manga focus lines radiating around it in the bike's accent.
 *
 * [focusX] is where the bike stands across the card (0..1); [floorY] where its
 * wheels touch the floor (0..1 of the height).
 */
@Composable
fun StudioBackdrop(
    accent: Color,
    modifier: Modifier = Modifier,
    focusX: Float = 0.5f,
    floorY: Float = 0.80f,
    base: Color = Color(0xFF060709),
) {
    androidx.compose.foundation.Canvas(modifier) {
        val w = size.width; val h = size.height
        val c = androidx.compose.ui.geometry.Offset(w * focusX, h * 0.5f)
        val r = maxOf(w, h) * 0.60f
        drawRect(base)
        // The cove: white at the bike, cool grey, then gone into the dark.
        drawCircle(
            brush = androidx.compose.ui.graphics.Brush.radialGradient(
                0f to Color(0xFFF8F9FB), 0.42f to Color(0xFFE6EAEF), 0.66f to Color(0xFFB7BEC8).copy(alpha = 0.75f),
                0.86f to Color(0xFF6B7380).copy(alpha = 0.25f), 1f to Color.Transparent,
                center = c, radius = r,
            ),
            radius = r, center = c,
        )
        // Accent rim light around the edge of the spot.
        drawCircle(
            brush = androidx.compose.ui.graphics.Brush.radialGradient(
                0.78f to Color.Transparent, 0.9f to accent.copy(alpha = 0.16f), 1f to Color.Transparent,
                center = c, radius = r * 1.05f,
            ),
            radius = r * 1.05f, center = c,
        )
        // Focus lines (集中線) over the cove's outer falloff: thin rays from the bike outwards.
        val rays = 28
        for (i in 0 until rays) {
            val a = i * (2 * Math.PI / rays) + (if (i % 2 == 0) 0.05 else -0.04)
            val dx = kotlin.math.cos(a).toFloat(); val dy = kotlin.math.sin(a).toFloat()
            drawLine(
                color = accent.copy(alpha = if (i % 3 == 0) 0.30f else 0.16f),
                start = androidx.compose.ui.geometry.Offset(c.x + dx * r * 0.58f, c.y + dy * r * 0.58f),
                end = androidx.compose.ui.geometry.Offset(c.x + dx * r * 1.6f, c.y + dy * r * 1.6f),
                strokeWidth = (if (i % 3 == 0) 2.2f else 1.2f) * density,
            )
        }
        // Floor: a bright pool, then the contact shadow right under the wheels.
        val fy = h * floorY
        drawOval(
            brush = androidx.compose.ui.graphics.Brush.radialGradient(
                0f to Color.White.copy(alpha = 0.9f), 1f to Color.Transparent,
                center = androidx.compose.ui.geometry.Offset(c.x, fy), radius = w * 0.46f,
            ),
            topLeft = androidx.compose.ui.geometry.Offset(c.x - w * 0.46f, fy - h * 0.09f),
            size = androidx.compose.ui.geometry.Size(w * 0.92f, h * 0.18f),
        )
        drawOval(
            brush = androidx.compose.ui.graphics.Brush.radialGradient(
                0f to Color.Black.copy(alpha = 0.38f), 0.6f to Color.Black.copy(alpha = 0.14f), 1f to Color.Transparent,
                center = androidx.compose.ui.geometry.Offset(c.x, fy), radius = w * 0.36f,
            ),
            topLeft = androidx.compose.ui.geometry.Offset(c.x - w * 0.36f, fy - h * 0.035f),
            size = androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.07f),
        )
    }
}

/**
 * A self-contained dark card with the brand's bike centred in it. Dark in
 * both themes on purpose: the art is white-on-dark, and a dark feature card
 * reads as intentional on the light Husqvarna screens too. Crossfades when
 * [brand] changes, so the brand picker's live preview animates.
 */
@Composable
fun BikeHeroCard(
    brand: Brand,
    modifier: Modifier = Modifier,
    model: BikeModel = BikeModel.RTR_160,
    corner: Dp = 20.dp,
    artAlignment: Alignment = Alignment.Center,
    artPadding: Dp = 14.dp,
    content: @Composable () -> Unit = {},
) {
    Crossfade(targetState = brand to model, animationSpec = tween(350), modifier = modifier, label = "bikeHero") { (b, m) ->
        val art = bikeArtFor(b, m)
        Box(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(corner))
                .background(art.cardColor),
        ) {
            // TVS bikes stand in the anime studio, centred on wherever the art sits.
            if (b == Brand.KTM) {
                val fx = when (artAlignment) {
                    Alignment.CenterStart, Alignment.TopStart, Alignment.BottomStart -> 0.40f
                    Alignment.CenterEnd, Alignment.TopEnd, Alignment.BottomEnd -> 0.60f
                    else -> 0.5f
                }
                StudioBackdrop(accent = m.accent, focusX = fx, floorY = 0.86f, base = art.cardColor, modifier = Modifier.fillMaxSize())
            }
            Image(
                bitmap = BikeBitmaps.get(androidx.compose.ui.platform.LocalContext.current, art.drawable),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().padding(artPadding),
                contentScale = ContentScale.Fit,
                alignment = artAlignment,
            )
            content()
        }
    }
}
