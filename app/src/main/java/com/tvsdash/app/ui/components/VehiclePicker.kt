package com.tvsdash.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import com.tvsdash.app.ui.theme.Barlow
import com.tvsdash.app.ui.theme.BarlowCondensed
import com.tvsdash.app.ui.theme.Ktm
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Card colour the full-colour art settles onto (same as the home card). */
private val CARD_DARK = Color(0xFF060709)
/** Blueprint paper, so a card never flashes black while its image decodes. */
private val BLUEPRINT_BLUE = Color(0xFF1D4E89)

/**
 * Swipe through every supported TVS as a blueprint. "This is my ride" (or a
 * tap on the centred card) "develops" that blueprint: an accent scan line
 * sweeps across, painting the full-colour bike in over the drawing, the
 * blueprint fades away, and then [onPicked] fires so the caller can move on.
 */
@Composable
fun VehiclePicker(
    initial: BikeModel,
    onPicked: (BikeModel) -> Unit,
    modifier: Modifier = Modifier,
    buttonLabel: String = "This is my ride",
) {
    val models = remember { BikeModel.entries.toList() }
    val pager = rememberPagerState(initialPage = models.indexOf(initial).coerceAtLeast(0)) { models.size }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var revealing by remember { mutableStateOf<Int?>(null) }
    val wipe = remember { Animatable(0f) }       // 0..1 colour art painted in, left to right
    val blueprintAlpha = remember { Animatable(1f) }

    val current = models[pager.currentPage]
    val accent by animateColorAsState(current.accent, tween(300), label = "pickerAccent")

    fun pick(page: Int) {
        if (revealing != null) return
        revealing = page
        scope.launch {
            if (pager.currentPage != page) pager.animateScrollToPage(page)
            wipe.snapTo(0f); blueprintAlpha.snapTo(1f)
            wipe.animateTo(1f, tween(950, easing = FastOutSlowInEasing))
            blueprintAlpha.animateTo(0f, tween(320, easing = LinearEasing))
            delay(650)   // let the finished bike sit for a beat before moving on
            onPicked(models[page])
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
      // Card + details float in the middle of the free space; the button stays at the bottom.
      Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.Center) {
        HorizontalPager(
            state = pager,
            // Wide side padding so the neighbouring blueprints peek in: it reads as swipeable.
            contentPadding = PaddingValues(horizontal = 40.dp),
            pageSpacing = 4.dp,
            userScrollEnabled = revealing == null,
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxWidth(),
        ) { page ->
            val m = models[page]
            val offset = abs((pager.currentPage - page) + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
            val isRevealing = revealing == page
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        val s = lerp(1f, 0.86f, offset)
                        scaleX = s; scaleY = s
                        alpha = lerp(1f, 0.45f, offset)
                    }
                    .fillMaxWidth()
                    .aspectRatio(1.66f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isRevealing) CARD_DARK else BLUEPRINT_BLUE)
                    .border(
                        if (page == pager.currentPage) 2.dp else 1.dp,
                        if (page == pager.currentPage) m.accent.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.15f),
                        RoundedCornerShape(14.dp),
                    )
                    .clickable(enabled = revealing == null && page == pager.currentPage) { pick(page) },
            ) {
                // The blueprint (fades out once the colour art has fully painted in).
                Image(
                    bitmap = BikeBitmaps.get(context, m.blueprint),
                    contentDescription = "${m.label} blueprint",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        alpha = if (isRevealing) blueprintAlpha.value else 1f
                    },
                )
                if (isRevealing) {
                    val p = wipe.value
                    // The studio shot (anime cove + full-colour bike), revealed left to
                    // right behind the scan line, replacing the blueprint.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .drawWithContent {
                                clipRect(right = size.width * p) { this@drawWithContent.drawContent() }
                            },
                    ) {
                        StudioBackdrop(accent = m.accent, floorY = 0.84f, base = CARD_DARK, modifier = Modifier.fillMaxSize())
                        Image(
                            bitmap = BikeBitmaps.get(context, m.art),
                            contentDescription = m.label,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp),
                        )
                    }
                    // The scan line: a bright accent edge with a soft glow trailing it.
                    if (p in 0.001f..0.999f) {
                        Box(Modifier.fillMaxSize().drawWithContent {
                            val x = size.width * p
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    listOf(Color.Transparent, m.accent.copy(alpha = 0.45f)),
                                    startX = x - 60.dp.toPx(), endX = x,
                                ),
                                topLeft = Offset(x - 60.dp.toPx(), 0f),
                                size = androidx.compose.ui.geometry.Size(60.dp.toPx(), size.height),
                            )
                            drawRect(
                                color = Color.White,
                                topLeft = Offset(x - 1.5.dp.toPx(), 0f),
                                size = androidx.compose.ui.geometry.Size(3.dp.toPx(), size.height),
                            )
                        })
                    }
                }
            }
        }

        Spacer(Modifier.height(18.dp))
        // Name + protocol status of the centred model.
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(
                current.label.uppercase(),
                color = accent, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold,
                fontStyle = FontStyle.Italic, fontSize = 34.sp, lineHeight = 34.sp, letterSpacing = (-0.4).sp,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(8.dp).clip(CircleShape)
                        .background(if (current.verified) Ktm.Green else Color(0xFFF5A300)),
                )
                Text(
                    if (current.verified) "${current.family} cluster · verified on a real bike"
                    else "${current.family} cluster · experimental, not yet tested",
                    color = Ktm.Muted2, fontFamily = Barlow, fontSize = 13.sp,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        // Page dots, tinted to the centred model.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            models.indices.forEach { i ->
                Box(
                    Modifier.padding(horizontal = 2.5.dp)
                        .size(width = if (i == pager.currentPage) 18.dp else 6.dp, height = 6.dp)
                        .clip(CircleShape)
                        .background(if (i == pager.currentPage) accent else Ktm.Bezel),
                )
            }
        }

      }
        Spacer(Modifier.height(18.dp))
        // Primary action in the centred model's own accent.
        val onAccent = if (0.2126f * current.accent.red + 0.7152f * current.accent.green + 0.0722f * current.accent.blue > 0.55f)
            Color(0xFF0B0C0E) else Color.White
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .clip(RoundedCornerShape(Ktm.RadiusRow))
                .background(accent)
                .clickable(enabled = revealing == null) { pick(pager.currentPage) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (revealing != null) "Loading your ${models[revealing!!].short}…" else buttonLabel.uppercase(),
                color = onAccent, fontFamily = BarlowCondensed, fontWeight = FontWeight.Bold,
                fontSize = 17.sp, letterSpacing = 1.4.sp,
            )
        }
    }
}
