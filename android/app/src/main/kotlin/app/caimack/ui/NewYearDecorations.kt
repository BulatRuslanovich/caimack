// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.caimack.R
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.delay

private const val GARLAND_CYCLE_MS = 36_000
private val bulbCycles = intArrayOf(7, 6, 5, 8, 4)

// Clear the bulbs with controls while letting the screen's own backdrop show through.
internal val NewYearGarlandInset = 24.dp
internal val LocalNewYearOverlayInset = staticCompositionLocalOf { 0.dp }

@Composable
internal fun NewYearGarland() {
    val palette = LocalPalette.current
    val wire = if (palette.dark) Color(0xFF5D6753) else Color(0xFF778575)
    val socket = if (palette.dark) Color(0xFF424A3B) else Color(0xFF58674F)
    val glass = listOf(Color(0xFFFFE1A1), Color(0xFFFFBBA7), Color(0xFFB5E4D2))
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val phase = if (systemMotionEnabled() && lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
        rememberInfiniteTransition(label = "garland").animateFloat(
            initialValue = 0f,
            targetValue = (2 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(GARLAND_CYCLE_MS, easing = LinearEasing)),
            label = "bulb glow",
        )
    } else null

    Canvas(
        Modifier.fillMaxWidth().height(29.dp).testTag("new-year-garland")
            .drawWithCache {
                val count = (size.width / 136.dp.toPx()).roundToInt().coerceAtLeast(1)
                val span = size.width / count
                val top = 3.dp.toPx()
                val depth = 11.dp.toPx()
                val wirePath = Path().apply {
                    moveTo(0f, top)
                    repeat(count) { i -> quadraticTo(span * (i + 0.5f), top + depth * 2, span * (i + 1), top) }
                }
                val bulbWidth = 6.dp.toPx()
                val bulbHeight = 9.dp.toPx()
                val glowRadius = 11.dp.toPx()
                val bulbs = (0 until count).flatMap { swag ->
                    listOf(0.13f, 0.31f, 0.5f, 0.69f, 0.87f).mapIndexed { index, t ->
                        val point = Offset(span * (swag + t), top + 4 * depth * t * (1 - t))
                        val color = glass[(index + swag) % glass.size]
                        val glow = Brush.radialGradient(listOf(color.copy(alpha = 0.40f), Color.Transparent), point, glowRadius)
                        val bulb = Brush.radialGradient(listOf(Color(0xFFFFF8DF), color), point + Offset(-bulbWidth * 0.18f, bulbHeight * 0.25f), bulbHeight)
                        Triple(point, glow, bulb)
                    }
                }
                onDrawBehind {
                    val cycle = phase?.value
                    drawPath(wirePath, wire, style = Stroke(1.dp.toPx()))
                    bulbs.forEachIndexed { index, (point, glow, bulb) ->
                        val glowAlpha = if (cycle == null) 1f else {
                            val angle = cycle * bulbCycles[index % bulbCycles.size] + index * 2.4 + (index / 5) * 0.9
                            (0.74 + 0.26 * sin(angle)).toFloat()
                        }
                        drawCircle(glow, glowRadius, point, alpha = glowAlpha)
                        drawRoundRect(socket, point - Offset(bulbWidth / 3, 1.dp.toPx()), Size(bulbWidth * 2 / 3, 3.dp.toPx()), CornerRadius(1.dp.toPx()))
                        drawOval(bulb, point + Offset(-bulbWidth / 2, 1.dp.toPx()), Size(bulbWidth, bulbHeight),
                            alpha = 0.84f + 0.16f * glowAlpha)
                    }
                }
            },
    ) {}
}

private const val FLURRY_DURATION_MS = 24_000
private const val FLURRY_INTERVAL_MS = 75_000L

@Composable
internal fun NewYearSnow(ink: Color, modifier: Modifier) {
    if (!systemMotionEnabled()) return

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase = remember { Animatable(0f) }
    var snowing by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                delay(1_800)
                while (true) {
                    phase.snapTo(0f)
                    snowing = true
                    phase.animateTo(1f, tween(FLURRY_DURATION_MS, easing = LinearEasing))
                    snowing = false
                    delay(FLURRY_INTERVAL_MS - FLURRY_DURATION_MS)
                }
            } finally {
                snowing = false
            }
        }
    }

    if (!snowing) return
    Canvas(modifier.drawWithCache {
        val random = Random(31)
        val count = (size.width * size.height / 180.dp.toPx().let { it * it }).roundToInt().coerceIn(8, 60)
        val flakes = List(count) { Offset(random.nextFloat(), random.nextFloat()) }
        onDrawBehind {
            val progress = phase.value
            val alpha = minOf(progress / 0.10f, (1 - progress) / 0.18f, 1f)
            flakes.forEachIndexed { index, point ->
                val near = index % 3 == 0
                val x = point.x * size.width + progress * if (near) 88.dp.toPx() else -65.dp.toPx()
                val y = (point.y * size.height + progress * if (near) 425.dp.toPx() else 280.dp.toPx()) % size.height
                drawCircle(ink.copy(alpha = alpha * if (near) 0.62f else 0.38f),
                    radius = (if (near) 1.65.dp else 1.dp).toPx(), center = Offset(x, y))
            }
        }
    }) {}
}

@Composable
internal fun Modifier.newYearSnowCap(): Modifier {
    if (!LocalNewYearActive.current) return this

    val cap = ImageBitmap.imageResource(R.drawable.new_year_snow_cap)
    val drift = ImageBitmap.imageResource(R.drawable.new_year_snow_drift)
    return drawWithCache {
        val left = (size.width * 0.28f).coerceAtMost(164.dp.toPx()).roundToInt()
        val right = (size.width * 0.23f).coerceAtMost(138.dp.toPx()).roundToInt()
        val inset = 6.dp.roundToPx()
        val capSize = IntSize(left, (left.toFloat() * cap.height / cap.width).roundToInt())
        val driftSize = IntSize(right, (right.toFloat() * drift.height / drift.width).roundToInt())
        val ice = Brush.horizontalGradient(listOf(Color.Transparent, Color(0x85D1E9F8), Color(0x10D1E9F8), Color(0x62D1E9F8), Color.Transparent))
        onDrawWithContent {
            drawContent()
            drawRect(ice, topLeft = Offset(inset.toFloat(), 0f), size = Size((size.width - 2 * inset).coerceAtLeast(0f), 1.dp.toPx()))
            drawImage(cap, dstOffset = IntOffset(inset, 2.dp.roundToPx() - capSize.height), dstSize = capSize)
            drawImage(drift, dstOffset = IntOffset(size.width.roundToInt() - right - inset, 2.dp.roundToPx() - driftSize.height), dstSize = driftSize)
        }
    }
}

@Composable
internal fun NewYearPlayerFrost(modifier: Modifier) {
    if (!LocalNewYearActive.current) return

    BoxWithConstraints(modifier.testTag("new-year-player-frost")) {
        val width = minOf(maxWidth * 0.31f, maxHeight * 0.40f, 280.dp)
        val safeTop = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
        val frost = painterResource(R.drawable.new_year_window_frost)
        val tint = ColorFilter.tint(Color(0xFFCEE6ED))
        Image(frost, null, Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = safeTop - 6.dp)
            .width(width).aspectRatio(36f / 25f).rotate(180f), alpha = 0.52f, colorFilter = tint)
        Image(frost, null, Modifier.align(Alignment.BottomStart).offset(x = (-6).dp, y = 18.dp)
            .width(width).aspectRatio(36f / 25f), alpha = 0.52f, colorFilter = tint)
    }
}
