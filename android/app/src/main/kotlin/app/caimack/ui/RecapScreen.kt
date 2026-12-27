// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.ui

import app.caimack.api.withNetworkRetries

import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.caimack.R
import app.caimack.api.Recap
import app.caimack.api.RecapTrack
import app.caimack.api.Track
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs

private const val RECAP = "recap"
private const val HOLD_MS = 250L
internal class RecapSlide(
    val scene: RecapScene,
    val durationMs: Int = 9000,
    val preview: Track? = null,
    val waitForAnswer: Boolean = false,
    val content: @Composable () -> Unit,
)

@Composable
fun RecapBanner() {
    if (!recommendationsEnabled()) return
    val container = LocalContainer.current
    val remote = LocalRemote.current
    var recap by remember(remote) { mutableStateOf(remote.cache[RECAP] as? Recap) }
    var open by remember(remote) { mutableStateOf(false) }

    LaunchedEffect(remote) {
        runCatching { withNetworkRetries { container.api.recap() } }.getOrNull()?.let { response ->
            if (!response.isSuccessful) return@let
            recap = response.body()?.takeIf { response.code() == 200 }
            val ready = recap
            if (ready != null) remote.cache[RECAP] = ready else remote.cache.remove(RECAP)
        }
    }

    val asked by container.openRecap.collectAsState()
    LaunchedEffect(asked, recap) {
        if (asked && recap != null) {
            open = true
            container.openRecap.value = false
        }
    }

    val shown = recap ?: return
    if (open) {
        Dialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            RecapStory(shown) { open = false }
        }
    }

    val colors = RecapScene.Intro.colors
    Row(
        Modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth()
            .clip(Radius.panel)
            .recapPaper(colors, 0.96f, 1.15f)
            .clickable(role = Role.Button) { open = true }
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RecapRecord(shown.topTracks.firstOrNull { it.track.hasCover }?.track, Modifier.size(60.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                stringResource(R.string.recap_banner, monthName(shown.year, shown.month)),
                style = Type.display.copy(fontSize = Type.heading.fontSize, lineHeight = Type.heading.lineHeight),
                color = colors.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(stringResource(R.string.recap_banner_note, listeningTime(shown.listenedSeconds)), style = Type.small, color = colors.ink)
        }
        Icon(Lucide.ChevronRight, null, tint = colors.ink, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun RecapStory(recap: Recap, onClose: () -> Unit) {
    val container = LocalContainer.current
    val repeatId = remember(recap.year, recap.month) {
        recap.topTracks.firstOrNull { it.plays >= 3 && !container.favorites.isFavorite(it.track) }?.track?.id
    }
    val slides = recapSlides(recap, recap.topTracks.firstOrNull { it.track.id == repeatId })
    StoryPlayer(slides, onClose)
}

@Composable
internal fun StoryPlayer(slides: List<RecapSlide>, onClose: () -> Unit, annual: Boolean = false, onReplay: () -> Unit = {}) {
    var index by remember { mutableIntStateOf(0) }
    var paused by remember { mutableStateOf(!ValueAnimator.areAnimatorsEnabled()) }
    var held by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val last = slides.lastIndex
    val current = index.coerceAtMost(last)
    val slide = slides[current]
    val heard = remember { mutableSetOf<String>() }
    val progress = remember(current) { mutableFloatStateOf(0f) }
    val go: (Int) -> Unit = { step -> index = (index.coerceAtMost(last) + step).coerceIn(0, last) }
    val latestGo by rememberUpdatedState(go)

    val playing = !paused && !held && !dragging && lifecycle == Lifecycle.State.RESUMED
    LaunchedEffect(current, playing, slide.waitForAnswer) {
        if (!playing || current == last || slide.waitForAnswer) return@LaunchedEffect
        // The story clock also works when reduced motion disables transition animations.
        val duration = slide.durationMs * 1_000_000L
        val start = withFrameNanos { it } - (progress.floatValue * duration).toLong()
        while (progress.floatValue < 1f) {
            progress.floatValue = withFrameNanos { ((it - start).toFloat() / duration).coerceIn(0f, 1f) }
        }
        latestGo(1)
    }

    BackHandler(onBack = onClose)
    val colors = slide.scene.colors
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    SideEffect {
        window?.let { dialog ->
            WindowCompat.getInsetsController(dialog, view).apply {
                isAppearanceLightStatusBars = colors.paper.luminance() > (if (annual) .39f else .5f)
                isAppearanceLightNavigationBars = isAppearanceLightStatusBars
            }
        }
    }
    val motion = !annual || systemMotionEnabled()
    val animation = if (!motion || (paused && progress.floatValue == 0f)) remember { mutableFloatStateOf(1f) } else progress
    CompositionLocalProvider(LocalRecapColors provides colors) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF171120), contentColor = colors.ink) {
            Box(contentAlignment = Alignment.Center) {
                Column(
                    Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxSize()
                        .then(if (annual) Modifier.yearPaper(remember { YearArt.Animated(1536) }, slide, current, animation)
                            else Modifier.recapPaper(colors, slide.scene.groovesX, slide.scene.groovesY))
                        .safeDrawingPadding()
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                ) {
                    Row(Modifier.fillMaxWidth().padding(top = 5.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        slides.indices.forEach { position ->
                            Box(Modifier.weight(1f).height(3.dp).drawBehind {
                                val rounded = CornerRadius(size.height / 2f)
                                drawRoundRect(colors.ink.copy(alpha = 0.23f), cornerRadius = rounded)
                                val fill = when {
                                    position < current || current == last -> 1f
                                    position == current -> progress.floatValue.coerceAtLeast(0.06f)
                                    else -> 0f
                                }
                                if (fill > 0) drawRoundRect(colors.ink, size = Size(size.width * fill, size.height), cornerRadius = rounded)
                            })
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(if (annual) R.string.year_title else R.string.recap_title), style = Type.heading, modifier = Modifier.weight(1f))
                        if (annual) {
                            val preview = remember(current, slide.preview?.id) {
                                slide.preview?.takeUnless { it.id in heard }
                            }
                            YearSound(current, preview, playing, slide.durationMs, heard)
                        }
                        RecapIconButton(
                            if (paused) Lucide.Play else Lucide.Pause,
                            stringResource(if (paused) R.string.recap_resume else R.string.recap_pause),
                        ) { paused = !paused }
                        RecapIconButton(Lucide.X, stringResource(R.string.recap_close), onClick = onClose)
                    }

                    AnimatedContent(
                        // Keep the outgoing slide on its own clock until it has faded away.
                        targetState = current to animation,
                        contentKey = { it.first },
                        modifier = Modifier.weight(1f).fillMaxWidth()
                            .pointerInput(Unit) {
                                var distance = 0f
                                detectHorizontalDragGestures(
                                    onDragStart = { distance = 0f; dragging = true },
                                    onDragEnd = {
                                        dragging = false
                                        if (abs(distance) >= 44.dp.toPx()) latestGo(if (distance < 0f) 1 else -1)
                                    },
                                    onDragCancel = { dragging = false },
                                    onHorizontalDrag = { _, amount -> distance += amount },
                                )
                            }
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    // Observe unconsumed taps after the buttons. The up helper
                                    // checks Final itself, so starting there can skip the release.
                                    val down = awaitFirstDown()
                                    held = true
                                    val up = try {
                                        waitForUpOrCancellation()
                                    } finally {
                                        held = false
                                    }
                                    if (up != null && up.uptimeMillis - down.uptimeMillis < HOLD_MS &&
                                        (up.position - down.position).getDistance() <= viewConfiguration.touchSlop
                                    ) {
                                        when {
                                            down.position.x < size.width * 0.22f -> latestGo(-1)
                                            down.position.x > size.width * 0.78f -> latestGo(1)
                                        }
                                    }
                                }
                            },
                        transitionSpec = { (fadeIn(tween(320)) + slideInVertically(tween(320)) { it / 48 }) togetherWith fadeOut(tween(150)) },
                        label = "recap slide",
                    ) { (shown, slideProgress) ->
                        slides.getOrNull(shown)?.let { item ->
                            CompositionLocalProvider(LocalRecapColors provides item.scene.colors, LocalYearProgress provides slideProgress) {
                                Column(
                                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                                    horizontalAlignment = if (annual) Alignment.CenterHorizontally else Alignment.Start,
                                ) { item.content() }
                            }
                        }
                    }

                    val position = stringResource(R.string.recap_position, current + 1, slides.size)
                    Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "%02d / %02d".format(currentLocale(), current + 1, slides.size),
                            style = Type.small,
                            modifier = Modifier.weight(1f).clearAndSetSemantics {
                                contentDescription = position
                                liveRegion = LiveRegionMode.Polite
                            },
                        )
                        if (current == last) RecapIconButton(Lucide.History, stringResource(R.string.recap_again), outline = true) {
                            heard.clear()
                            onReplay()
                            index = 0
                        }
                        RecapIconButton(Lucide.ChevronLeft, stringResource(R.string.recap_previous), outline = true, enabled = current > 0) { go(-1) }
                        RecapIconButton(Lucide.ChevronRight, stringResource(R.string.recap_next), outline = true, enabled = current < last) { go(1) }
                    }
                }
            }
        }
    }
}

private fun recapSlides(recap: Recap, repeat: RecapTrack?): List<RecapSlide> = buildList {
    add(RecapSlide(RecapScene.Intro, 7000) { Intro(recap) })
    add(RecapSlide(RecapScene.Time) { TimeSlide(recap) })
    if (recap.topArtists.isNotEmpty()) add(RecapSlide(RecapScene.Artist, 12000) { ArtistSlide(recap) })
    if (recap.topTracks.isNotEmpty()) add(RecapSlide(RecapScene.Track, 12000) { TrackSlide(recap) })
    repeat?.let { add(RecapSlide(RecapScene.Repeat) { RepeatSlide(it) }) }
    if (recap.daySeconds.any { it > 0 }) add(RecapSlide(RecapScene.Day) { DaySlide(recap) })
    if (dominantDaypart(recap.hourSeconds) != null) add(RecapSlide(RecapScene.Hours) { HoursSlide(recap) })
    recap.soundOfMonth?.let { add(RecapSlide(RecapScene.Sound) { SoundSlide(it) }) }
    recap.newArtists?.let { add(RecapSlide(RecapScene.Discoveries) { DiscoveriesSlide(recap, it) }) }
    add(RecapSlide(RecapScene.Summary) { SummarySlide(recap) })
}

@Composable
internal fun currentLocale(): Locale = LocalResources.current.configuration.locales[0]

@Composable
internal fun monthName(year: Int, month: Int): String =
    LocalDate.of(year, month, 1).month.getDisplayName(TextStyle.FULL_STANDALONE, currentLocale()).lowercase(currentLocale())
