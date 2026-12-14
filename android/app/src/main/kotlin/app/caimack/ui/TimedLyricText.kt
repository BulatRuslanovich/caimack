// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import app.caimack.api.LyricLine
import app.caimack.api.LyricWord

internal fun lyricWordProgress(word: LyricWord, positionMs: Long): Float = lyricProgress(word.at, word.end, positionMs)

private fun lyricProgress(start: Long, end: Long, positionMs: Long): Float = when {
    positionMs < start -> 0f
    positionMs >= end -> 1f
    else -> ((positionMs - start).toDouble() / (end - start)).toFloat()
}

@Composable
internal fun TimedLyricText(
    line: LyricLine,
    positionMs: () -> Long,
    style: TextStyle,
    foreground: Color,
    upcoming: Color,
    modifier: Modifier = Modifier,
    lineEndMs: Long? = null,
) {
    var layout by remember(line) { mutableStateOf<TextLayoutResult?>(null) }
    val measured = layout
    val geometry = remember(line, measured, lineEndMs) {
        // Geometry belongs to the text layout, not the playback clock or recomposition.
        if (measured == null) return@remember emptyList()
        fun span(from: Int, to: Int, at: Long, end: Long): HighlightGeometry {
            val boxes = (from until to).map { character ->
                val box = measured.getBoundingBox(character)
                box to (measured.getBidiRunDirection(character) == ResolvedTextDirection.Rtl)
            }.distinctBy { it.first }
            return HighlightGeometry(at, end, boxes, boxes.sumOf { it.first.width.toDouble() }.toFloat(),
                Path().apply { boxes.forEach { addRect(it.first) } })
        }
        if (line.words.isEmpty()) {
            return@remember if (lineEndMs != null && lineEndMs > line.at && line.text.isNotBlank()) {
                listOf(span(0, line.text.length, line.at, lineEndMs))
            } else emptyList()
        }
        var offset = 0
        line.words.map { word ->
            val stop = (offset + word.text.length).coerceAtMost(line.text.length)
            val geometry = span(offset, stop, word.at, word.end)
            offset = stop
            geometry
        }
    }
    // Read the frame clock in drawing, keeping the rest of the lyrics out of recomposition.
    Text(
        line.text.ifBlank { "♪" },
        style = style,
        color = upcoming,
        onTextLayout = { layout = it },
        modifier = modifier.drawWithCache {
            val path = Path()
            onDrawWithContent {
                drawContent()
                if (measured == null || geometry.isEmpty()) return@onDrawWithContent
                val position = positionMs()
                if (position == Long.MIN_VALUE) return@onDrawWithContent
                path.reset()
                for (span in geometry) {
                    val progress = lyricProgress(span.at, span.end, position)
                    if (progress == 0f) continue
                    if (progress == 1f) { path.addPath(span.full); continue }
                    var remaining = span.width * progress
                    for ((box, rtl) in span.boxes) {
                        val width = remaining.coerceIn(0f, box.width.coerceAtLeast(0f))
                        if (width > 0f) path.addRect(if (rtl) Rect(box.right - width, box.top, box.right, box.bottom)
                            else Rect(box.left, box.top, box.left + width, box.bottom))
                        remaining -= box.width
                    }
                }
                if (!path.isEmpty) clipPath(path) { drawText(measured, color = foreground) }
            }
        },
    )
}

private class HighlightGeometry(val at: Long, val end: Long, val boxes: List<Pair<Rect, Boolean>>, val width: Float, val full: Path)
