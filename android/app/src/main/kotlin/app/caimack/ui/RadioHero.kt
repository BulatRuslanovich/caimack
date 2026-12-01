// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.api.RadioRequest
import app.caimack.api.Track
import kotlinx.coroutines.launch

@Composable
internal fun RadioHero(candidates: List<Track>) {
    val container = LocalContainer.current
    val offline = LocalOfflineLibrary.current
    val palette = LocalPalette.current
    val festive = LocalNewYearActive.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playback by container.player.state.collectAsStateWithLifecycle()
    val radio = displayedRadio()
    val active = radio.active && playback.current != null && radio.seedTrackId == null
    val playing = active && playback.playing
    var starting by remember { mutableStateOf(false) }
    val lead = (if (active) playback.current else null) ?: candidates.firstOrNull { it.hasCover } ?: candidates.firstOrNull()
    val sleeves = (if (active) playback.queue.drop(playback.index + 1) else candidates)
        .filter { it.hasCover && (it.albumId ?: it.id) != (lead?.albumId ?: lead?.id) }
        .distinctBy { it.albumId ?: it.id }.take(2)
    val artists = (listOfNotNull(lead?.takeIf { it.hasCover }) + sleeves)
        .flatMap { track -> track.artists?.takeIf { it.isNotEmpty() }?.map { it.name } ?: listOf(track.artistName) }
        .filter { it.isNotBlank() }.distinct().joinToString(", ")
    val tone by animateColorAsState(rememberVividToneColor(listOfNotNull(lead?.let { trackCover(it) })), tween(1000), label = "radio-light")
    val action = stringResource(when {
        starting -> R.string.radio_tile_starting
        playing -> R.string.action_pause
        active -> R.string.radio_hero_resume
        else -> R.string.radio_hero_start
    })

    val actionLabel = "${stringResource(R.string.radio_mine)}: $action"
    val edge = if (palette.dark) Color(0xFF94744D) else Color(0xFF9C7951)
    val evergreen = if (palette.dark) Color(0xFF214638) else Color(0xFFD3E6D9)
    val cranberry = if (palette.dark) Color(0xFF743D41) else Color(0xFFE4BABB)
    Column(
        Modifier.padding(horizontal = 16.dp).fillMaxWidth().testTag("personal-radio")
            .then(if (festive) Modifier.border(1.dp, edge, Radius.hero) else Modifier)
            .musicSurface(palette)
            .drawBehind {
                if (festive) {
                    drawRect(Brush.horizontalGradient(0.31f to palette.card, 0.88f to evergreen))
                    drawRect(Brush.radialGradient(listOf(cranberry, cranberry.copy(alpha = 0f)),
                        Offset(size.width * 0.99f, size.height * 0.89f), size.width * 0.49f))
                }
                val strength = (if (palette.dark) 0.22f else 0.16f) * if (festive) 0.4f else 1f
                val light = tone.copy(alpha = tone.alpha * strength)
                drawRect(Brush.radialGradient(listOf(light, Color.Transparent),
                    Offset(size.width * 0.85f, size.height * 0.25f), size.width * 0.85f))
            }.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 124.dp)) {
            val sceneOffset = if (festive) 52.dp - (maxWidth - 272.dp).coerceIn(0.dp, 42.dp) else 52.dp
            Box(Modifier.align(Alignment.CenterEnd).offset(x = sceneOffset).width(138.dp).height(132.dp)) {
                if (festive) NewYearRadioSleeve(Modifier.align(Alignment.CenterStart).offset(x = (-12).dp)
                    .size(108.dp).rotate(-10f).shadow(8.dp, Radius.cover))
                VinylFace(lead, spinning = playing && !playback.buffering,
                    Modifier.align(Alignment.TopEnd).size(132.dp))
                sleeves.reversed().forEachIndexed { index, track ->
                    Cover(trackCover(track, small = false), track.albumTitle ?: track.title,
                        Modifier.align(Alignment.BottomStart).offset(x = (24 + index * 16).dp, y = (-12 - index * 8).dp)
                            .size(88.dp).rotate(if (index == 0) -14f else 10f).shadow(12.dp, Radius.cover))
                }
            }
            Column(Modifier.fillMaxWidth(0.56f).align(Alignment.CenterStart),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.radio_mine), style = Type.title.copy(fontSize = 22.sp, lineHeight = 28.sp))
                Text(artists.ifEmpty { stringResource(if (offline) R.string.radio_local_description else R.string.radio_hero_description) },
                    style = Type.small, color = palette.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Row(Modifier.heightIn(min = 48.dp).testTag("radio-toggle").semantics { contentDescription = actionLabel }.clip(CircleShape).background(palette.action)
                    .clickable(enabled = !starting, role = Role.Button) {
                        if (active) container.player.toggle()
                        else {
                            starting = true
                            scope.launch {
                                try {
                                    val batch = container.radio(RadioRequest(null, emptyList(), radioMode = "personal"))
                                    if (batch.tracks.isEmpty()) Toast.makeText(context, R.string.radio_failed, Toast.LENGTH_SHORT).show()
                                    else container.player.playMyRadio(batch)
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    Toast.makeText(context, R.string.radio_failed, Toast.LENGTH_SHORT).show()
                                } finally { starting = false }
                            }
                        }
                    }.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(if (playing) Lucide.Pause else Lucide.Play, null, tint = palette.onAction, modifier = Modifier.size(18.dp))
                    Text(action, style = Type.small, color = palette.onAction, modifier = Modifier.weight(1f, fill = false))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(palette.cabinetEdge))
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Lucide.Radio, null, tint = palette.primary, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                PlaybackTitle(if (active) playback.current!!.title else stringResource(if (offline) R.string.radio_local_collection else R.string.radio_hero_ready),
                    playing = active && playback.soundingTrack != null, style = Type.small, maxLines = 1)
                if (active || !offline) Text(if (active) artistsOf(playback.current!!) else stringResource(R.string.radio_hero_hint),
                    style = Type.tiny, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            sleeves.firstOrNull()?.let { next ->
                Cover(trackCover(next), next.albumTitle ?: next.title, Modifier.size(36.dp))
            }
        }
    }
}

@Composable
private fun VinylFace(track: Track?, spinning: Boolean, modifier: Modifier) {
    val reduced = !systemMotionEnabled()
    val festive = LocalNewYearActive.current
    val pressing = if (festive) ImageBitmap.imageResource(R.drawable.new_year_cherry_vinyl) else null
    val angle = remember { Animatable(0f) }
    LaunchedEffect(spinning, reduced) {
        while (spinning && !reduced) {
            angle.animateTo(angle.value + 360f, tween(CHERRY_ROTATION_MS, easing = LinearEasing))
            angle.snapTo(angle.value % 360f)
        }
    }
    Box(modifier.shadow(16.dp, CircleShape).graphicsLayer { rotationZ = angle.value }.clip(CircleShape).background(Color(0xFF111314))) {
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2
            if (pressing != null) {
                drawCherryPressing(pressing, radius)
                drawCherryReflection(radius, radius * 0.42f)
                return@Canvas
            }
            var groove = radius * 0.43f
            while (groove < radius) {
                drawCircle(Color.White.copy(alpha = 0.055f), groove, style = Stroke(0.7.dp.toPx()))
                groove += 2.2.dp.toPx()
            }
            drawCircle(Brush.sweepGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.12f),
                Color.Transparent, Color.Transparent, Color.White.copy(alpha = 0.07f), Color.Transparent)),
                style = Stroke(radius * 0.55f))
        }
        if (festive) CherryRecordLabel(track?.let { trackCover(it) }, track?.let { it.albumTitle ?: it.title }.orEmpty(),
            Modifier.align(Alignment.Center).fillMaxSize(0.42f))
        else if (track != null) Cover(trackCover(track), track.albumTitle ?: track.title,
            Modifier.align(Alignment.Center).fillMaxSize(0.4f), round = true)
    }
}
