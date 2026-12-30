// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.caimack.api.Track
import kotlin.math.hypot
import kotlin.math.max

internal data class RecapColors(val paper: Color, val ink: Color, val accent: Color)

internal enum class RecapScene(paper: Long, ink: Long, accent: Long, val groovesX: Float = 1f, val groovesY: Float = 0.9f) {
    Year(0xFF121019, 0xFFFCFAFF, 0xFFB9AFFF),
    Galaxy(0xFF121019, 0xFFFCFAFF, 0xFFB9AFFF),
    Lavender(0xFFBCB2FF, 0xFF17121F, 0xFF423265),
    Mint(0xFFB7F4D0, 0xFF17121F, 0xFF124936),
    Intro(0xFFDBC9F5, 0xFF302043, 0xFF693B83),
    Time(0xFFDCF4C2, 0xFF293D25, 0xFF35592E, groovesY = 0.36f),
    Artist(0xFFFFCABB, 0xFF4A222D, 0xFF912D4F, 0.08f, 0.32f),
    Track(0xFFD5DFFF, 0xFF24325E, 0xFF414998, groovesY = 0.45f),
    Repeat(0xFFFFD1ED, 0xFF502344, 0xFF8D3062, 0.25f, 0.48f),
    Day(0xFFFFDFA3, 0xFF50331B, 0xFF703917, 0.13f),
    Hours(0xFF262347, 0xFFF0E2FF, 0xFFE9B4FF, 0.12f, 0.24f),
    Sound(0xFFC6EEE2, 0xFF193E3E, 0xFF236263, groovesY = 0.44f),
    Discoveries(0xFFF3EDB5, 0xFF40311C, 0xFF6F5131, 0.28f, 0.78f),
    Summary(0xFFFFD2B6, 0xFF362046, 0xFF73355C, groovesY = 1.02f);

    val colors = RecapColors(Color(paper), Color(ink), Color(accent))
}

internal val LocalRecapColors = staticCompositionLocalOf { RecapScene.Intro.colors }

internal fun Modifier.recapPaper(colors: RecapColors, groovesX: Float, groovesY: Float) = drawWithCache {
    val origin = Offset(size.width * groovesX, size.height * groovesY)
    val outer = hypot(max(origin.x, size.width - origin.x), max(origin.y, size.height - origin.y))
    val step = 12.dp.toPx()
    val stroke = Stroke(width = 0.8.dp.toPx())
    onDrawBehind {
        drawRect(colors.paper)
        var radius = step
        while (radius < outer) {
            drawCircle(colors.ink.copy(alpha = 0.16f * (1f - radius / outer)), radius, origin, style = stroke)
            radius += step
        }
    }
}

@Composable
internal fun RecapRecord(track: Track?, modifier: Modifier = Modifier) {
    Box(
        modifier.clip(CircleShape).drawWithCache {
            val sheen = Brush.sweepGradient(
                0f to Color.Transparent, 0.19f to Color(0x4DC3A5F0), 0.34f to Color.Transparent,
                0.56f to Color.Transparent, 0.7f to Color(0x62C3A5F0), 0.84f to Color.Transparent,
                center = Offset(size.width / 2f, size.height / 2f),
            )
            val groove = Stroke(width = 0.7.dp.toPx())
            val step = 3.dp.toPx()
            onDrawBehind {
                val rim = size.minDimension / 2f
                drawCircle(Color(0xFF231C31))
                var radius = rim * 0.39f
                while (radius < rim) {
                    drawCircle(Color(0xFF443750), radius = radius, style = groove)
                    radius += step
                }
                drawCircle(sheen)
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize(0.39f).clip(CircleShape).background(Color(0xFFDDADF0)), contentAlignment = Alignment.Center) {
            if (track == null) {
                Icon(Lucide.AudioLines, null, tint = Color(0xFF302043), modifier = Modifier.fillMaxSize(0.5f))
            } else {
                Cover(trackCover(track, small = false), "", Modifier.fillMaxSize(), round = true, fadeIn = false)
                Box(Modifier.fillMaxSize(0.09f).clip(CircleShape).background(Color(0xFF231831)))
            }
        }
    }
}

@Composable
internal fun RecapIconButton(icon: ImageVector, label: String, outline: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val ink = LocalRecapColors.current.ink.copy(alpha = if (enabled) 1f else 0.34f)
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .then(if (outline) Modifier.border(1.dp, ink.copy(alpha = ink.alpha * 0.36f), CircleShape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = ink, modifier = Modifier.size(20.dp)) }
}

@Composable
internal fun RecapAction(
    label: String,
    icon: ImageVector,
    primary: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = LocalRecapColors.current
    val ink = (if (primary) colors.paper else colors.ink).copy(alpha = if (enabled) 1f else 0.56f)
    Row(
        Modifier.heightIn(min = 48.dp).clip(CircleShape)
            .then(if (primary) Modifier.background(colors.ink) else Modifier.border(1.dp, colors.ink.copy(alpha = 0.38f), CircleShape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(17.dp))
        Text(label, style = Type.small.copy(fontWeight = FontWeight.Bold), color = ink)
    }
}
