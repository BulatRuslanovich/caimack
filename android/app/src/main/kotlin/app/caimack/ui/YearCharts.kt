// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.caimack.R
import app.caimack.api.YearStar
import app.caimack.api.YearStory
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@Composable
internal fun YearCalendar(data: YearStory) {
    val progress = LocalYearProgress.current
    val start = LocalDate.parse(data.fromDate).dayOfWeek.value - 1
    val weeks = (data.daySeconds.size + start + 6) / 7
    val peak = data.daySeconds.max().coerceAtLeast(1)
    val color = LocalRecapColors.current.ink
    Canvas(Modifier.fillMaxWidth().height(minOf(175.dp, 344.dp * 7 / weeks))) {
        val step = min(size.width / weeks, size.height / 7)
        val left = (size.width - step * weeks) / 2
        data.daySeconds.forEachIndexed { index, seconds ->
            val t = (progress.floatValue * 22f - index * 3f / data.daySeconds.size).coerceIn(0f, 1f)
            val day = start + index
            val side = step * (.3f + .56f * t)
            val gap = (step - side) / 2
            val ink = if (seconds == peak) Color(0xFFFF874F) else color
            drawRoundRect(ink, Offset(left + step * (day / 7) + gap, step * (day % 7) + gap), Size(side, side),
                CornerRadius(side * .24f), alpha = .12f + .88f * sqrt(seconds.toFloat() / peak))
        }
    }
}

@Composable
private fun activeMonth(data: YearStory): Int {
    val progress = LocalYearProgress.current
    val months = remember(data) { data.activeMonths().ifEmpty { listOf(0) } }
    val month by remember(progress, months) {
        derivedStateOf { months[(progress.floatValue * 1.16f * months.size).toInt().coerceIn(months.indices)] }
    }
    return month
}

@Composable
internal fun ArtistRace(data: YearStory) {
    val progress = LocalYearProgress.current
    val month = activeMonth(data)
    val rows = data.topArtists.map { it.artist to it.monthSeconds.take(month + 1).sum() }.sortedByDescending { it.second }
    val peak = rows.first().second.coerceAtLeast(1)
    val height = 60.dp
    val brush = Brush.horizontalGradient(listOf(Color(0xFF9C8CFF), Color(0xFFC0EFCB), Color(0xFFFFBE63)))
    YearLabel(if (data.activeMonths().size > 1) R.string.year_race else R.string.listening_artists)
    YearHeading(monthName(data.year, month + 1).replaceFirstChar { it.titlecase(currentLocale()) })
    Box(Modifier.fillMaxWidth().height(height * rows.size)) {
        rows.forEachIndexed { index, (artist, total) ->
            key(artist.id) {
                val y = animateDpAsState(height * index, tween(780), label = "rank")
                val width = animateFloatAsState(total.toFloat() / peak, tween(850), label = "listening")
                Column(Modifier.fillMaxWidth().offset { IntOffset(0, y.value.roundToPx()) }) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                        Text("${index + 1} · ${artist.name}", Modifier.weight(1f).padding(end = 9.dp), style = Type.track, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(R.string.unit_minutes, (total / 60.0).roundToInt()), style = Type.body)
                    }
                    Box(Modifier.fillMaxWidth().height(12.dp).graphicsLayer {
                        transformOrigin = TransformOrigin(0f, .5f)
                        scaleX = width.value * (progress.floatValue * 10).coerceAtMost(1f)
                    }.background(brush, CircleShape))
                }
            }
        }
    }
    YearNote(stringResource(R.string.year_race_note))
}

// The galaxy spins around Y. Prefer different heights so the names stay apart through the turn.
internal fun galaxyLabels(stars: List<YearStar>): List<Int> {
    val labels = mutableListOf<Int>()
    for (spacing in listOf(.2f, 0f)) {
        stars.forEachIndexed { index, star ->
            if (star.artist.isNotBlank() && labels.none {
                stars[it].artist == star.artist || abs(stars[it].position[1] - star.position[1]) < spacing
            }) {
                labels.add(index)
                if (labels.size == 3) return labels
            }
        }
    }
    return labels
}

@Composable
internal fun MusicalGalaxy(data: YearStory) {
    val progress = LocalYearProgress.current
    val month = activeMonth(data)
    val context = LocalContext.current
    val labels = remember(data.galaxy) { galaxyLabels(data.galaxy) }
    YearHeading(stringResource(R.string.year_galaxy))
    Box(Modifier.size(minOf(398.dp, storyWindowHeight() * .45f)).aspectRatio(1f).drawWithCache {
        val font = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 12.dp.toPx()
            textAlign = Paint.Align.CENTER
            typeface = YearArt.black(context)
        }
        val outline = Paint(font).apply {
            color = YearArt.INK
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 3.dp.toPx()
        }
        val glow = Brush.radialGradient(listOf(Color(0x914C3499), Color.Transparent))
        val stars = data.galaxy
        val last = mutableMapOf<String, Int>()
        val previous = IntArray(stars.size) { i -> last.put(stars[i].artist, i) ?: -1 }
        val points = Array(stars.size) { Offset.Zero }
        val maxWidth = min(112.dp.toPx(), size.width / 2)
        val names = labels.map {
            TextUtils.ellipsize(stars[it].artist, font, maxWidth, TextUtils.TruncateAt.END).toString()
        }
        val halfWidths = names.map { font.measureText(it) / 2 + outline.strokeWidth }
        val origins = Array(labels.size) { Offset.Zero }
        val peak = stars.first().plays
        val radii = FloatArray(stars.size) { (1.5f + 7f * sqrt(stars[it].plays.toFloat() / peak)) * size.minDimension / 800 }
        onDrawBehind {
            drawRect(glow)
            val time = progress.floatValue * 15
            val spin = time * .24f
            val c = cos(spin)
            val s = sin(spin)
            val tilt = .44f * sin(time * .57f)
            val up = cos(tilt)
            val forward = sin(tilt)
            val depth = size.minDimension * (1f - .55f * exp(-time * 1.5f))
            stars.forEachIndexed { index, star ->
                val x = star.position[0] - .5f
                val y = star.position[1] - .5f
                val z = star.position[2] - .5f
                val side = z * c - x * s
                val distance = side * up - y * forward
                val zoom = depth / (1.04f - distance * .54f)
                val point = center + Offset((x * c + z * s) * zoom, (y * up + side * forward) * zoom)
                points[index] = point
                val active = star.months and (1 shl month) != 0
                val radius = radii[index] * (1f + distance * .5f) * if (star.favorite) 1.24f else 1f
                val color = when {
                    !active -> Color(0x5CB8AAFF)
                    star.favorite -> Color(0xFFFFE370)
                    else -> Color(0xFFCBFFEA)
                }
                val prev = previous[index]
                if (prev >= 0) drawLine(Color(0xFFAE9BFF), points[prev], point, .55.dp.toPx(), alpha = if (active) .30f else .08f)
                drawCircle(color, radius, point)
                if (active && star.favorite) {
                    val flash = radius * (2.1f + .6f * cos(time * 3f + index))
                    drawLine(color, point - Offset(flash, 0f), point + Offset(flash, 0f), .7.dp.toPx())
                    drawLine(color, point - Offset(0f, flash), point + Offset(0f, flash), .7.dp.toPx())
                }
                if (active && radius > 1.dp.toPx()) {
                    drawCircle(color, radius * (2.1f + .4f * sin(time * 4 + index)), point, alpha = .17f)
                }
            }
            labels.forEachIndexed { order, index ->
                val point = points[index]
                val margin = halfWidths[order]
                val x = point.x.coerceIn(margin, size.width - margin)
                val y = (point.y - 10.dp.toPx()).coerceAtLeast(font.textSize)
                origins[order] = Offset(x, y)
                // Fade the lower-ranked name as the text bounds approach each other.
                var room = 1f
                for (i in 0 until order) {
                    val dx = abs(x - origins[i].x) - margin - halfWidths[i]
                    val dy = abs(y - origins[i].y) - font.textSize * 1.25f
                    room = min(room, maxOf(dx, dy) / font.textSize)
                }
                if (room <= 0f) return@forEachIndexed
                font.alpha = (255 * room * room * (3 - 2 * room)).roundToInt()
                outline.alpha = font.alpha
                drawContext.canvas.nativeCanvas.apply {
                    drawText(names[order], x, y, outline)
                    drawText(names[order], x, y, font)
                }
            }
        }
    })
    YearNote(monthName(data.year, month+1).replaceFirstChar { it.titlecase(currentLocale()) }, true)
}
