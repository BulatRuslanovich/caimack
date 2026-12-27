// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.caimack.R
import app.caimack.YearRecaps
import app.caimack.api.Track
import app.caimack.api.YearPlaylist
import app.caimack.api.withNetworkRetries

internal val LocalYearProgress = compositionLocalOf<FloatState> { mutableFloatStateOf(1f) }

internal fun Modifier.yearPaper(art: YearArt.Animated, slide: RecapSlide, index: Int, progress: FloatState) = drawWithCache {
    val paper = slide.scene.colors.paper
    val light = slide.scene == RecapScene.Mint || slide.scene == RecapScene.Lavender
    val wash = Brush.radialGradient(
        .23f to paper, .51f to paper.copy(alpha = .83f), .85f to paper.copy(alpha = if (light) .52f else .06f),
        radius = size.height * .57f,
    )
    val edges = Brush.verticalGradient(
        0f to paper.copy(alpha = .89f), .14f to Color.Transparent, .86f to Color.Transparent, 1f to paper.copy(alpha = .87f),
    )
    onDrawBehind {
        drawRect(paper)
        if (slide.scene == RecapScene.Galaxy) return@onDrawBehind
        val time = progress.floatValue * slide.durationMs / 1000f
        val x = if (light) .9f else if (index % 3 == 2) .22f else .46f
        val y = if (light) .09f else if (index % 3 == 2) .85f else .5f
        art.rings(drawContext.canvas.nativeCanvas, size.width * x, size.height * y,
            size.width * (if (light) 1.14f else 1.99f), index * 64f + time * 11f)
        drawRect(wash)
        drawRect(edges)
    }
}

@Composable
internal fun YearBanner(onPlaylist: (String) -> Unit) {
    val container = LocalContainer.current
    val edition by container.years.edition.collectAsStateWithLifecycle()
    val recap = edition?.takeIf { it.account == container.accountKey }?.data ?: return
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        recap.story?.let { story ->
            val art = remember { YearArt.Animated(640) }
            val turn = if (systemMotionEnabled()) rememberInfiniteTransition(label = "year").animateFloat(
                initialValue = 0f, targetValue = 360f, label = "grooves",
                animationSpec = infiniteRepeatable(tween(42_000, easing = LinearEasing)),
            ) else null
            Box(
                Modifier.fillMaxWidth().clip(Radius.panel).drawWithCache {
                    val mask = Brush.horizontalGradient(.42f to Color(YearArt.INK), 1f to Color.Transparent)
                    onDrawBehind {
                        drawRect(Color(YearArt.INK))
                        art.rings(drawContext.canvas.nativeCanvas, .95f*size.width, 0f, .52f*size.width, turn?.value ?: 18f)
                        drawRect(mask)
                    }
                }.clickable(role = Role.Button) { container.years.open.value = YearRecaps.HOME }
                    .heightIn(min = 105.dp).padding(horizontal = 18.dp, vertical = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Column(Modifier.fillMaxWidth(.7f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.year_intro, story.year), color = Color(YearArt.LILAC), style = Type.section.copy(fontWeight = FontWeight.Black))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.year_start), color = Color.White, style = Type.small)
                        Icon(Lucide.ChevronRight, null, Modifier.size(16.dp), tint = Color.White)
                    }
                }
            }
        }
        recap.playlists.forEach { mix -> YearMix(mix) { onPlaylist(mix.id) } }
    }
}

@Composable
internal fun YearMix(mix: YearPlaylist, insideStory: Boolean = false, onOpen: () -> Unit) {
    val media = LocalContainer.current.media
    val title = stringResource(R.string.year_playlist, mix.year)
    val ink = if (insideStory) LocalRecapColors.current.ink else LocalPalette.current.foreground
    Row(Modifier.fillMaxWidth().clip(Radius.panel).background(Color(YearArt.LILAC).copy(alpha = .14f))
        .clickable(role = Role.Button, onClick = onOpen).padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(media.playlistCover(mix.id, mix.hasCover, null, small = true), title, Modifier.size(50.dp), square = true)
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.track, color = ink)
            Text(if (insideStory) stringResource(R.string.year_open) else pluralStringResource(R.plurals.count_tracks, mix.trackCount, mix.trackCount),
                style = Type.small, color = ink.copy(alpha = .77f))
        }
        Icon(Lucide.ChevronRight, null, Modifier.size(18.dp), tint = ink)
    }
}

@Composable
internal fun YearHost(onPlaylist: (String) -> Unit) {
    val container = LocalContainer.current
    val years = container.years
    val source by years.open.collectAsStateWithLifecycle()
    val request = source ?: return
    val current by years.edition.collectAsStateWithLifecycle()
    val edition = current?.takeIf {
        it.account == container.accountKey && (request == YearRecaps.HOME || request == it.invitation)
    } ?: return
    val data = remember(edition.account, edition.invitation) { edition.data }
    val story = data.story ?: return
    val close = { years.open.value = null }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        LaunchedEffect(request) {
            withFrameNanos { }
            years.displayed(request)
        }
        var answer by remember { mutableStateOf<String?>(null) }
        var record by remember { mutableIntStateOf(0) }
        val mix = data.playlists.firstOrNull { it.year == story.year }
        val available = LocalAvailableTracks.current.takeIf { LocalOfflineLibrary.current }
        var tracks by remember(mix) { mutableStateOf(emptyList<Track>()) }
        LaunchedEffect(mix, available != null) {
            if (mix != null) runCatching { withNetworkRetries { years.playlist(mix.id) } }.onSuccess { tracks = it.tracks }
        }
        val music = remember(story, tracks, available, answer) { YearPreviews(story, tracks, available, answer) }
        val slides = yearSlides(story, mix, music, { answer = it }, record, { record = (record + 1) % story.topAlbums.size }) {
            close()
            onPlaylist(it)
        }
        StoryPlayer(slides, close, annual = true, onReplay = { record = 0; answer = null })
    }
}
