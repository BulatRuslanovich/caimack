// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.caimack.R
import kotlin.math.roundToInt

internal const val CHERRY_ROTATION_MS = 24_000
internal val CherryVinyl = Color(0xFF781B37)
internal val CherryLabel = Color(0xFFE8C999)
internal val CherrySpindle = Color(0xFF482B25)

internal fun DrawScope.drawCherryPressing(bitmap: ImageBitmap, radius: Float, center: Offset = this.center) {
    val disc = Path().apply { addOval(Rect(center, radius)) }
    val diameter = (radius * 2).roundToInt()
    clipPath(disc) {
        drawCircle(CherryVinyl, radius, center)
        drawImage(bitmap, dstOffset = IntOffset((center.x - radius).roundToInt(), (center.y - radius).roundToInt()),
            dstSize = IntSize(diameter, diameter))
        var groove = radius * 0.35f
        while (groove < radius) {
            drawCircle(Color(0x66230913), groove, center, style = Stroke(0.65.dp.toPx()))
            drawCircle(Color(0x35FFDAD1), groove + 0.75.dp.toPx(), center, style = Stroke(0.55.dp.toPx()))
            groove += 2.7.dp.toPx()
        }
        drawCircle(Color(0xFF5B1528), radius, center, style = Stroke(2.dp.toPx()))
    }
}

internal fun DrawScope.drawCherryReflection(radius: Float, label: Float) {
    val sheen = Brush.sweepGradient(
        0.03f to Color.Transparent, 0.075f to Color(0x66FFEDC8), 0.12f to Color.Transparent,
        0.50f to Color.Transparent, 0.57f to Color(0x4DFFE0AF), 0.62f to Color.Transparent,
        center = center,
    )
    rotate(-50f) { drawCircle(sheen, (radius + label) / 2, style = Stroke(radius - label)) }
}

@Composable
internal fun CherryRecordLabel(cover: String?, title: String, modifier: Modifier) {
    Box(modifier.clip(CircleShape).border(1.dp, CherryLabel, CircleShape), contentAlignment = Alignment.Center) {
        Cover(cover, title, Modifier.fillMaxSize(0.94f), round = true, fadeIn = false) {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0.57f to Color(0xFF29453E), 0.58f to CherryLabel,
                0.65f to Color(0xFF98613F), 0.67f to CherryLabel,
            ))) {
                BrandWordmark(CherryLabel, Modifier.align(BiasAlignment(0f, -0.55f)).fillMaxWidth(0.65f).fillMaxHeight(0.19f))
            }
        }
        Box(Modifier.fillMaxSize(0.11f).clip(CircleShape).background(CherrySpindle))
    }
}

@Composable
internal fun NewYearRecordSleeve(vertical: Boolean) {
    val frost = ImageBitmap.imageResource(R.drawable.new_year_window_frost)
    Canvas(Modifier.fillMaxSize().drawWithCache {
        val hole = Offset(size.width * if (vertical) 0.46f else 0.64f, size.height * if (vertical) 0.36f else 0.46f)
        val radius = size.minDimension * 0.185f
        val paper = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addOval(Rect(hole, radius))
        }
        val cover = Brush.linearGradient(listOf(Color(0xFF3F5B50), Color(0xFF1D3831)))
        val foil = Color(0xFFD6AA66)
        val stamp = IntSize((size.width * 0.6f).roundToInt(), (size.width * 0.6f * frost.height / frost.width).roundToInt())
        onDrawBehind {
            drawPath(paper, cover)
            clipPath(paper) {
                drawCircle(foil.copy(alpha = 0.65f), radius, hole, style = Stroke(3.dp.toPx()))
                drawCircle(foil.copy(alpha = 0.38f), radius * 1.15f, hole, style = Stroke(1.dp.toPx()))
                val spine = size.width * 0.024f
                drawRect(Color(0xFF1D3831), size = Size(spine, size.height))
                drawLine(foil.copy(alpha = 0.35f), Offset(spine, 0f), Offset(spine, size.height))
                drawImage(frost, dstOffset = IntOffset(spine.roundToInt(), size.height.roundToInt() - stamp.height),
                    dstSize = stamp, colorFilter = ColorFilter.tint(foil), alpha = 0.78f)
            }
        }
    }) {}
}

@Composable
internal fun NewYearRadioSleeve(modifier: Modifier) {
    Canvas(modifier.drawWithCache {
        val paper = Brush.linearGradient(listOf(Color(0xFFF3DFB7), Color(0xFFD9B685), Color(0xFFAA835C)))
        onDrawBehind {
            drawRect(paper)
            val spine = size.width * 0.05f
            val foil = Color(0xFFA1774D)
            drawLine(foil, Offset(spine, 0f), Offset(spine, size.height), 1.dp.toPx())
            drawRect(Color(0xFFE6CD9D), style = Stroke(1.dp.toPx()))
            val origin = Offset(size.width * 1.05f, size.height * 1.12f)
            repeat(8) { i -> drawCircle(foil.copy(alpha = 0.55f), size.width * (0.25f + i * 0.13f), origin, style = Stroke(1.dp.toPx())) }
        }
    }) {}
}
